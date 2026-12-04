package com.ticketing.stock;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import com.ticketing.infra.dynamo.Attr;
import com.ticketing.infra.dynamo.TicketingProperties;
import com.ticketing.infra.dynamo.Times;
import com.ticketing.infra.dynamo.TransactionCancellations;
import com.ticketing.reservation.domain.ReservationStatus;
import com.ticketing.reservation.repository.ReservationRepository;
import com.ticketing.stock.cache.StockCache;
import com.ticketing.stock.metrics.StockMetricTrace;
import com.ticketing.stock.metrics.StockMetrics;

import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.CancellationReason;
import software.amazon.awssdk.services.dynamodb.model.Put;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem;
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException;
import software.amazon.awssdk.services.dynamodb.model.Update;

/**
 * StockService 의 DynamoDB 구현 (재고 차감 + 예매 확정). 예매 워커가 메시지 하나당 deduct() 를 한 번 호출합니다.
 *
 * <h3>한 번의 TransactWriteItems 로 동시에 (전부 성공 or 전부 실패)</h3>
 * <ol>
 *   <li>⑤ stock_deductions Put (샤드별 차감 수량 allocations 포함), 조건 attribute_not_exists(reservation_id)
 *       → 같은 예매 중복 차감 방지(멱등성)</li>
 *   <li>④ ticket_stock 샤드 Update (1개 또는 여러 개), remaining = remaining - take, 조건 remaining >= take
 *       → 초과 판매 방지</li>
 *   <li>① reservations Update, PENDING → CONFIRMED (+expires_at), 조건 status = PENDING → 상태 꼬임 방지</li>
 * </ol>
 *
 * <h3>샤드 선택</h3>
 * <ol>
 *   <li>빠른 경로: 무작위 샤드부터 한 샤드에서 전량 차감을 시도하고, 부족하면 다음 샤드로 넘어갑니다.
 *       쓰기가 샤드 하나에만 가므로 충돌이 적습니다.</li>
 *   <li>스냅샷 재확인: 모든 샤드 시도가 실패하면 <b>수량과 관계없이</b> 모든 샤드를 TransactGetItems 스냅샷으로 읽어
 *       계획을 다시 세웁니다. 한 샤드로 부족하지만 합계는 충분한 경우(예: 2장 요청, 샤드마다 1장)는 여러 샤드에서 나눠 빼고,
 *       시도하는 사이 다른 샤드로 재고가 복구된 경우(예: [0,1] 에서 A 실패 → A 복구 → B 구매로 B 실패)도 놓치지 않습니다.</li>
 *   <li>스냅샷 합계가 요청 수량보다 적을 때만 FAILED(fail_reason=SOLD_OUT) 입니다.</li>
 * </ol>
 *
 * <h3>SOLD_OUT 의 의미와 보장 범위</h3>
 * <ul>
 *   <li><b>SOLD_OUT = "스냅샷 시점의 잔여 재고가 요청 수량보다 적었다"</b> 입니다. 재고 0장을 뜻하지 않습니다.
 *       예: 1장 남았을 때 2장 요청은 SOLD_OUT 입니다.</li>
 *   <li>보장은 <b>스냅샷을 읽은 시점 기준</b>입니다. 스냅샷을 읽은 뒤 FAILED 를 쓰기 전에 다른 예매의 복구가 커밋되면,
 *       이 예매는 FAILED 로 남고 재고는 그 뒤에 다시 생길 수 있습니다. 결과는 스냅샷 시점과는 일치하므로 정합성 문제는 아니며,
 *       복구가 매진 플래그를 끄므로 이후 예매는 그 재고를 정상적으로 살 수 있습니다.</li>
 *   <li>캐시의 매진 플래그({@code stock:{id}:soldout})는 이와 달리 <b>스냅샷 합계가 0일 때만</b> 켭니다.</li>
 *   <li>매진 처리는 재고를 건드리지 않으므로 별도의 조건부 쓰기(status = PENDING)로 해도 재고 정합성이 유지됩니다.</li>
 * </ul>
 */
@Service
@ConditionalOnProperty(name = "ticketing.storage", havingValue = TicketingProperties.DYNAMODB)
public class DynamoStockService implements StockService {

    private static final Logger log = LoggerFactory.getLogger(DynamoStockService.class);

    public static final String FAIL_REASON_SOLD_OUT = "SOLD_OUT";

    private final DynamoDbClient dynamo;
    private final StockInventoryService inventory;
    private final ReservationRepository reservations;
    private final StockCache cache;
    private final TicketingProperties props;
    private final StockMetrics metrics;

    public DynamoStockService(DynamoDbClient dynamo, StockInventoryService inventory,
                              ReservationRepository reservations, StockCache cache, TicketingProperties props,
                              StockMetrics metrics) {
        this.dynamo = dynamo;
        this.inventory = inventory;
        this.reservations = reservations;
        this.cache = cache;
        this.props = props;
        this.metrics = metrics;
    }

    /**
     * 재고를 차감합니다. 처리가 끝나면 결과·처리 시간·샤드 충돌 횟수 등을 지표 로그(JSON 한 줄)로 남깁니다.
     */
    @Override
    public DeductResult deduct(String reservationId, String ticketItemId, int quantity, Instant expiresAt) {
        if (quantity < 1) {
            throw new IllegalArgumentException("quantity는 1 이상이어야 합니다: " + quantity);
        }
        StockMetricTrace trace = metrics.startDeduct(reservationId, ticketItemId, quantity);
        try {
            DeductResult result = doDeduct(reservationId, ticketItemId, quantity, expiresAt, trace);
            metrics.finish(trace, result.name());
            return result;
        } catch (RetryableStockException e) {
            metrics.finish(trace, "RETRYABLE");
            throw e;
        } catch (RuntimeException e) {
            metrics.finish(trace, "ERROR");
            throw e;
        }
    }

    private DeductResult doDeduct(String reservationId, String ticketItemId, int quantity, Instant expiresAt,
                                  StockMetricTrace trace) {
        int shardCount = inventory.shardCount(ticketItemId);
        trace.shards(shardCount);
        trace.path("none");
        int start = ThreadLocalRandom.current().nextInt(shardCount);

        // 1) 빠른 경로: 한 샤드에서 전량 차감
        for (int offset = 0; offset < shardCount; offset++) {
            int shardNo = (start + offset) % shardCount;
            Map<String, Integer> single = Map.of(Attr.shardPk(ticketItemId, shardNo), quantity);
            Attempt attempt = tryWithRetry(reservationId, ticketItemId, quantity, single, expiresAt, trace);
            switch (attempt) {
                case SUCCESS -> {
                    trace.path("single");
                    cache.decrement(ticketItemId, quantity);
                    return DeductResult.CONFIRMED;
                }
                case ALREADY_DEDUCTED -> {
                    return DeductResult.ALREADY_PROCESSED;
                }
                case RESERVATION_NOT_PENDING -> {
                    return notPendingResult(reservationId);
                }
                case INSUFFICIENT, CONTENDED -> {
                    // 이 샤드는 재고 부족이거나 충돌이 계속됨 → 다음 샤드
                }
            }
        }

        // 2) 모든 샤드 시도가 실패해도 바로 매진으로 정하지 않음.
        //    샤드를 하나씩 시도하는 사이에 다른 샤드로 재고가 복구됐을 수 있고(예: [0,1] 에서 A 실패 → A 복구 +1 → B 구매로 B 실패),
        //    한 샤드로는 부족해도 합계는 충분할 수 있으므로, 수량과 관계없이 스냅샷으로 다시 읽고 계획해 차감한다.
        //    계속 충돌하면 RetryableStockException 으로 메시지를 재전달시킨다.
        DeductResult retried = deductAcrossShards(reservationId, ticketItemId, quantity, expiresAt, trace);
        if (retried != null) {
            return retried;
        }

        // 3) 스냅샷 합계가 요청 수량보다 적을 때만 매진 (스냅샷 시점 기준. 그 뒤에 커밋된 복구는 이 예매에 반영되지 않음)
        return handleSoldOut(reservationId, ticketItemId, trace);
    }

    /**
     * 샤드별 잔여를 읽고 여러 샤드에서 나눠 빼는 계획을 세워 한 트랜잭션으로 보냅니다.
     * 그 사이 다른 요청이 샤드를 줄여 조건이 깨지면 다시 읽고 다시 계획합니다.
     *
     * @return 처리 결과, 또는 스냅샷 합계가 요청 수량보다 적으면 null (→ 매진 처리)
     */
    private DeductResult deductAcrossShards(String reservationId, String ticketItemId, int quantity,
                                           Instant expiresAt, StockMetricTrace trace) {
        int maxRetries = props.stock().maxConflictRetries();
        for (int attempt = 0; ; attempt++) {
            trace.snapshotRead();
            Map<String, Integer> plan = planAllocation(inventory.readShardRemaining(ticketItemId), quantity);
            if (plan == null) {
                return null; // 전체 합계도 부족
            }
            Attempt result = tryOnce(reservationId, ticketItemId, quantity, plan, expiresAt, trace);
            switch (result) {
                case SUCCESS -> {
                    trace.path(plan.size() > 1 ? "split" : "replan");
                    cache.decrement(ticketItemId, quantity);
                    return DeductResult.CONFIRMED;
                }
                case ALREADY_DEDUCTED -> {
                    return DeductResult.ALREADY_PROCESSED;
                }
                case RESERVATION_NOT_PENDING -> {
                    return notPendingResult(reservationId);
                }
                default -> {
                    // INSUFFICIENT(읽은 뒤 다른 요청이 먼저 가져감) 또는 CONTENDED → 다시 읽고 다시 계획
                }
            }
            if (attempt >= maxRetries) {
                throw new RetryableStockException(
                        "여러 샤드 차감 중 경합이 계속되어 나중에 다시 시도합니다. reservationId=" + reservationId, null);
            }
            backoff(attempt);
        }
    }

    /**
     * 잔여가 많은 샤드부터 필요한 만큼 가져가는 계획. 합계가 부족하면 null.
     * 예: 2장 요청, {T#0=1, T#1=0, T#2=1} → {T#0=1, T#2=1}
     */
    static Map<String, Integer> planAllocation(Map<String, Long> remainingByShard, int quantity) {
        List<Map.Entry<String, Long>> shards = new ArrayList<>(remainingByShard.entrySet());
        shards.sort(Map.Entry.<String, Long>comparingByValue(Comparator.reverseOrder())
                .thenComparing(Map.Entry.comparingByKey()));
        Map<String, Integer> plan = new LinkedHashMap<>();
        int need = quantity;
        for (Map.Entry<String, Long> shard : shards) {
            if (need == 0) {
                break;
            }
            int take = (int) Math.min(shard.getValue(), need);
            if (take > 0) {
                plan.put(shard.getKey(), take);
                need -= take;
            }
        }
        return need == 0 ? plan : null;
    }

    private DeductResult handleSoldOut(String reservationId, String ticketItemId, StockMetricTrace trace) {
        boolean changed = reservations.transitionStatus(reservationId, ReservationStatus.PENDING,
                ReservationStatus.FAILED, null, FAIL_REASON_SOLD_OUT);

        // 예매의 SOLD_OUT 은 "요청 수량보다 적음"이지만, 캐시 매진 플래그는 "0장"일 때만 켬
        // (예: 1장 남았을 때 2장 요청은 SOLD_OUT 이어도, 1장 요청은 계속 받아야 하므로 플래그는 켜지 않음)
        trace.snapshotRead();
        long remaining = inventory.sumRemainingFromDb(ticketItemId);
        cache.setRemaining(ticketItemId, remaining);
        if (remaining == 0) {
            cache.markSoldOut(ticketItemId);
        }
        if (changed) {
            return DeductResult.SOLD_OUT;
        }
        return notPendingResult(reservationId);
    }

    private DeductResult notPendingResult(String reservationId) {
        return reservations.findById(reservationId).isPresent()
                ? DeductResult.ALREADY_PROCESSED
                : DeductResult.RESERVATION_NOT_FOUND;
    }

    /** TransactionConflict(다른 요청과 같은 아이템을 동시에 수정) 일 때만 짧게 쉬고 같은 계획으로 재시도 */
    private Attempt tryWithRetry(String reservationId, String ticketItemId, int quantity,
                                 Map<String, Integer> allocations, Instant expiresAt, StockMetricTrace trace) {
        int maxRetries = props.stock().maxConflictRetries();
        for (int attempt = 0; ; attempt++) {
            Attempt result = tryOnce(reservationId, ticketItemId, quantity, allocations, expiresAt, trace);
            if (result != Attempt.CONTENDED) {
                return result;
            }
            if (attempt >= maxRetries) {
                log.debug("샤드 충돌 재시도 초과 reservationId={} allocations={}", reservationId, allocations);
                return Attempt.CONTENDED;
            }
            backoff(attempt);
        }
    }

    private Attempt tryOnce(String reservationId, String ticketItemId, int quantity,
                            Map<String, Integer> allocations, Instant expiresAt, StockMetricTrace trace) {
        trace.attempt();
        try {
            dynamo.transactWriteItems(b -> b.transactItems(
                    buildItems(reservationId, ticketItemId, quantity, allocations, expiresAt)));
            return Attempt.SUCCESS;
        } catch (TransactionCanceledException e) {
            Attempt result = classify(e, allocations.size());
            if (result == Attempt.CONTENDED) {
                // 재시도는 처리량 제한 때도 하지만, 지표의 충돌 수는 실제 TransactionConflict 만 셈
                if (TransactionCancellations.hasConflict(e)) {
                    trace.conflict();
                }
            } else if (result == Attempt.INSUFFICIENT) {
                trace.shardMiss();
            }
            return result;
        }
    }

    /**
     * 취소 사유 해석. CancellationReasons 는 요청 순서대로
     * [0] 차감 기록, [1..n] 재고 샤드, [n+1] 예매 의 결과를 줍니다.
     * 조건 실패가 아니라 충돌(TransactionConflict)만 있으면 CONTENDED → 재시도
     */
    private static Attempt classify(TransactionCanceledException e, int shardItems) {
        List<CancellationReason> reasons = e.cancellationReasons();
        if (failed(reasons, 0)) {
            return Attempt.ALREADY_DEDUCTED;
        }
        if (failed(reasons, shardItems + 1)) {
            return Attempt.RESERVATION_NOT_PENDING;
        }
        for (int i = 1; i <= shardItems; i++) {
            if (failed(reasons, i)) {
                return Attempt.INSUFFICIENT;
            }
        }
        return Attempt.CONTENDED;
    }

    private static boolean failed(List<CancellationReason> reasons, int idx) {
        return reasons != null && reasons.size() > idx
                && "ConditionalCheckFailed".equals(reasons.get(idx).code());
    }

    private List<TransactWriteItem> buildItems(String reservationId, String ticketItemId, int quantity,
                                               Map<String, Integer> allocations, Instant expiresAt) {
        String nowStr = Times.now();
        AttributeValue nowV = AttributeValue.fromS(nowStr);
        List<TransactWriteItem> items = new ArrayList<>();

        Map<String, AttributeValue> allocationsAttr = new HashMap<>();
        allocations.forEach((pk, take) -> allocationsAttr.put(pk, AttributeValue.fromN(Integer.toString(take))));

        // [0] 차감 기록
        items.add(TransactWriteItem.builder().put(Put.builder()
                .tableName(props.tables().stockDeductions())
                .item(Map.of(
                        Attr.RESERVATION_ID, AttributeValue.fromS(reservationId),
                        Attr.TICKET_ITEM_ID, AttributeValue.fromS(ticketItemId),
                        Attr.ALLOCATIONS, AttributeValue.fromM(allocationsAttr),
                        Attr.QUANTITY, AttributeValue.fromN(Integer.toString(quantity)),
                        Attr.STATUS, AttributeValue.fromS("DEDUCTED"),
                        Attr.CREATED_AT, nowV))
                .conditionExpression("attribute_not_exists(" + Attr.RESERVATION_ID + ")")
                .build()).build());

        // [1..n] 재고 샤드 차감
        allocations.forEach((shardPk, take) -> items.add(TransactWriteItem.builder().update(Update.builder()
                .tableName(props.tables().ticketStock())
                .key(Map.of(Attr.PK, AttributeValue.fromS(shardPk)))
                .updateExpression("SET #r = #r - :q, #u = :now")
                .conditionExpression("#r >= :q")
                .expressionAttributeNames(Map.of("#r", Attr.REMAINING, "#u", Attr.UPDATED_AT))
                .expressionAttributeValues(Map.of(
                        ":q", AttributeValue.fromN(Integer.toString(take)), ":now", nowV))
                .build()).build()));

        // [n+1] 예매 확정
        items.add(TransactWriteItem.builder().update(Update.builder()
                .tableName(props.tables().reservations())
                .key(Map.of(Attr.RESERVATION_ID, AttributeValue.fromS(reservationId)))
                .updateExpression("SET #s = :confirmed, #e = :exp, #u = :now")
                .conditionExpression("#s = :pending")
                .expressionAttributeNames(Map.of(
                        "#s", Attr.STATUS, "#e", Attr.EXPIRES_AT, "#u", Attr.UPDATED_AT))
                .expressionAttributeValues(Map.of(
                        ":confirmed", AttributeValue.fromS(ReservationStatus.CONFIRMED.name()),
                        ":pending", AttributeValue.fromS(ReservationStatus.PENDING.name()),
                        ":exp", AttributeValue.fromS(Times.format(expiresAt)),
                        ":now", nowV))
                .build()).build());

        // 순서가 중요: classify() 가 이 순서로 취소 사유를 읽음
        return items;
    }

    private static void backoff(int attempt) {
        long maxMillis = 10L * (1L << Math.min(attempt, 5)); // 10, 20, 40ms ... (지터 포함)
        try {
            Thread.sleep(ThreadLocalRandom.current().nextLong(1, maxMillis + 1));
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("재고 차감 중 인터럽트", ie);
        }
    }

    private enum Attempt {
        SUCCESS, INSUFFICIENT, CONTENDED, ALREADY_DEDUCTED, RESERVATION_NOT_PENDING
    }
}
