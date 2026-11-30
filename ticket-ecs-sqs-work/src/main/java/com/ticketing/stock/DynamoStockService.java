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
import com.ticketing.reservation.domain.ReservationStatus;
import com.ticketing.reservation.repository.ReservationRepository;
import com.ticketing.stock.cache.StockCache;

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
 *   <li>나눠 차감: 어느 샤드도 혼자서는 부족하지만 합계는 충분하면(예: 2장 요청, 샤드마다 1장),
 *       샤드별 잔여를 읽어 여러 샤드에서 나눠 빼는 트랜잭션을 보냅니다.</li>
 *   <li>합계도 부족할 때만 FAILED(fail_reason=SOLD_OUT) 입니다. 그래서 재고가 남아 있는데 실패하는 일은 없습니다.</li>
 * </ol>
 * 매진 처리는 재고를 건드리지 않으므로 별도의 조건부 쓰기(status = PENDING)로 해도 정합성이 유지됩니다.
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

    public DynamoStockService(DynamoDbClient dynamo, StockInventoryService inventory,
                              ReservationRepository reservations, StockCache cache, TicketingProperties props) {
        this.dynamo = dynamo;
        this.inventory = inventory;
        this.reservations = reservations;
        this.cache = cache;
        this.props = props;
    }

    @Override
    public DeductResult deduct(String reservationId, String ticketItemId, int quantity, Instant expiresAt) {
        if (quantity < 1) {
            throw new IllegalArgumentException("quantity는 1 이상이어야 합니다: " + quantity);
        }
        int shardCount = inventory.shardCount(ticketItemId);
        int start = ThreadLocalRandom.current().nextInt(shardCount);
        boolean anyContended = false;

        // 1) 빠른 경로: 한 샤드에서 전량 차감
        for (int offset = 0; offset < shardCount; offset++) {
            int shardNo = (start + offset) % shardCount;
            Map<String, Integer> single = Map.of(Attr.shardPk(ticketItemId, shardNo), quantity);
            Attempt attempt = tryWithRetry(reservationId, ticketItemId, quantity, single, expiresAt);
            switch (attempt) {
                case SUCCESS -> {
                    cache.decrement(ticketItemId, quantity);
                    return DeductResult.CONFIRMED;
                }
                case ALREADY_DEDUCTED -> {
                    return DeductResult.ALREADY_PROCESSED;
                }
                case RESERVATION_NOT_PENDING -> {
                    return notPendingResult(reservationId);
                }
                case INSUFFICIENT -> {
                    // 이 샤드는 재고 부족 → 다음 샤드
                }
                case CONTENDED -> anyContended = true; // 충돌만 계속됨 → 일단 다음 샤드
            }
        }

        // 2) 나눠 차감: 한 샤드로는 부족하지만 합계는 충분할 수 있음
        if (shardCount > 1 && quantity > 1) {
            DeductResult split = deductAcrossShards(reservationId, ticketItemId, quantity, expiresAt);
            if (split != null) {
                return split;
            }
        } else if (anyContended) {
            // 재고가 남았을 수도 있는 샤드가 있으므로 매진으로 확정하지 않음 → 메시지 재전달로 다시 시도
            throw new RetryableStockException(
                    "샤드 쓰기 충돌이 계속되어 나중에 다시 시도합니다. reservationId=" + reservationId, null);
        }

        // 3) 합계도 부족 → 매진
        return handleSoldOut(reservationId, ticketItemId);
    }

    /**
     * 샤드별 잔여를 읽고 여러 샤드에서 나눠 빼는 계획을 세워 한 트랜잭션으로 보냅니다.
     * 그 사이 다른 요청이 샤드를 줄여 조건이 깨지면 다시 읽고 다시 계획합니다.
     *
     * @return 처리 결과, 또는 합계가 부족하면 null (→ 매진 처리)
     */
    private DeductResult deductAcrossShards(String reservationId, String ticketItemId, int quantity,
                                           Instant expiresAt) {
        int maxRetries = props.stock().maxConflictRetries();
        for (int attempt = 0; ; attempt++) {
            Map<String, Integer> plan = planAllocation(inventory.readShardRemaining(ticketItemId), quantity);
            if (plan == null) {
                return null; // 전체 합계도 부족
            }
            Attempt result = tryOnce(reservationId, ticketItemId, quantity, plan, expiresAt);
            switch (result) {
                case SUCCESS -> {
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

    private DeductResult handleSoldOut(String reservationId, String ticketItemId) {
        boolean changed = reservations.transitionStatus(reservationId, ReservationStatus.PENDING,
                ReservationStatus.FAILED, null, FAIL_REASON_SOLD_OUT);

        // 진짜 0장인지 DynamoDB로 확인한 뒤에만 매진 플래그를 켬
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
                                 Map<String, Integer> allocations, Instant expiresAt) {
        int maxRetries = props.stock().maxConflictRetries();
        for (int attempt = 0; ; attempt++) {
            Attempt result = tryOnce(reservationId, ticketItemId, quantity, allocations, expiresAt);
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
                            Map<String, Integer> allocations, Instant expiresAt) {
        try {
            dynamo.transactWriteItems(b -> b.transactItems(
                    buildItems(reservationId, ticketItemId, quantity, allocations, expiresAt)));
            return Attempt.SUCCESS;
        } catch (TransactionCanceledException e) {
            return classify(e, allocations.size());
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
