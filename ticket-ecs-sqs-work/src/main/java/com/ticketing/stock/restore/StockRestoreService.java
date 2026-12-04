package com.ticketing.stock.restore;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

import org.springframework.stereotype.Service;

import com.ticketing.stock.cache.StockCache;
import com.ticketing.stock.metrics.StockMetricTrace;
import com.ticketing.stock.metrics.StockMetrics;
import com.ticketing.infra.dynamo.TicketingProperties;
import com.ticketing.stock.RetryableStockException;
import com.ticketing.infra.dynamo.Attr;
import com.ticketing.infra.dynamo.Times;
import com.ticketing.infra.dynamo.TransactionCancellations;
import com.ticketing.reservation.domain.Reservation;
import com.ticketing.reservation.repository.ReservationRepository;
import com.ticketing.reservation.domain.ReservationStatus;

import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.CancellationReason;
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse;
import software.amazon.awssdk.services.dynamodb.model.Put;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem;
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException;
import software.amazon.awssdk.services.dynamodb.model.Update;

/**
 * 재고 복구. 만료·결제 실패·오류 처리(김가은 님 Lambda 또는 /expire, /restore API)가 restore() 를 호출합니다.
 * 예매에는 fail_reason 으로 복구 사유(EXPIRED, PAYMENT_FAILED, WORKER_ERROR)를 남깁니다.
 *
 * <h3>한 번의 TransactWriteItems 로 네 가지를 동시에 (전부 성공 or 전부 실패)</h3>
 * <ol>
 *   <li>[0] ① reservations: CONFIRMED → EXPIRED / CANCELLED_RESTORED, 조건 status = CONFIRMED
 *       (EXPIRED 는 추가로 expires_at <= 지금) → 결제(PAID)와 만료가 동시에 와도 하나만 성공</li>
 *   <li>[1] ⑤ stock_deductions: DEDUCTED → RESTORED, 조건 status = DEDUCTED → 재고 두 번 복구 방지</li>
 *   <li>[2] ② stock_restore_logs: Put, 조건 attribute_not_exists(reservation_id) → 복구 이력 1건</li>
 *   <li>[3..] ④ ticket_stock: 차감 기록의 allocations 대로, 차감했던 바로 그 샤드들에 각각 remaining + take</li>
 * </ol>
 */
@Service
@ConditionalOnProperty(name = "ticketing.storage", havingValue = TicketingProperties.DYNAMODB)
public class StockRestoreService {

    private static final int IDX_RESERVATION = 0;
    private static final int IDX_DEDUCTION = 1;
    private static final int IDX_LOG = 2;
    private static final int IDX_FIRST_STOCK = 3;

    private static final String DEDUCTED = "DEDUCTED";
    private static final String RESTORED = "RESTORED";

    private final DynamoDbClient dynamo;
    private final ReservationRepository reservations;
    private final StockCache cache;
    private final TicketingProperties props;
    private final StockMetrics metrics;

    public StockRestoreService(DynamoDbClient dynamo, ReservationRepository reservations,
                               StockCache cache, TicketingProperties props, StockMetrics metrics) {
        this.dynamo = dynamo;
        this.reservations = reservations;
        this.cache = cache;
        this.props = props;
        this.metrics = metrics;
    }

    /**
     * 재고를 복구합니다. 처리가 끝나면 결과·처리 시간·충돌 횟수를 지표 로그(JSON 한 줄)로 남깁니다.
     */
    public RestoreResult restore(String reservationId, RestoreReason reason) {
        StockMetricTrace trace = metrics.startRestore(reservationId, reason.name());
        try {
            RestoreResult result = doRestore(reservationId, reason, trace);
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

    private RestoreResult doRestore(String reservationId, RestoreReason reason, StockMetricTrace trace) {
        // 1) 차감 기록에서 "어느 샤드에서 몇 장 뺐는지" 확인
        GetItemResponse deduction = dynamo.getItem(b -> b.tableName(props.tables().stockDeductions())
                .key(Map.of(Attr.RESERVATION_ID, AttributeValue.fromS(reservationId)))
                .consistentRead(true));
        if (!deduction.hasItem()) {
            return RestoreResult.NOTHING_TO_RESTORE;
        }
        Map<String, AttributeValue> d = deduction.item();
        if (RESTORED.equals(d.get(Attr.STATUS).s())) {
            return RestoreResult.ALREADY_RESTORED;
        }
        String ticketItemId = d.get(Attr.TICKET_ITEM_ID).s();
        int quantity = Integer.parseInt(d.get(Attr.QUANTITY).n());
        trace.ticketItemId(ticketItemId);
        trace.quantity(quantity);
        Map<String, Integer> allocations = new LinkedHashMap<>();
        d.get(Attr.ALLOCATIONS).m().forEach((shardPk, take) -> allocations.put(shardPk, Integer.parseInt(take.n())));

        // 2) 트랜잭션 (충돌이면 짧게 쉬고 재시도)
        int maxRetries = props.stock().maxConflictRetries();
        for (int attempt = 0; ; attempt++) {
            trace.attempt();
            try {
                dynamo.transactWriteItems(b -> b.transactItems(
                        buildItems(reservationId, reason, ticketItemId, allocations, quantity)));
                break;
            } catch (TransactionCanceledException e) {
                RestoreResult result = classify(e, reservationId, allocations.size());
                if (result != null) {
                    return result;
                }
                // 재시도는 처리량 제한 때도 하지만, 지표의 충돌 수는 실제 TransactionConflict 만 셈
                if (TransactionCancellations.hasConflict(e)) {
                    trace.conflict();
                }
                if (attempt >= maxRetries) {
                    throw new RetryableStockException(
                            "재고 복구 쓰기 충돌이 계속되어 나중에 다시 시도합니다. reservationId=" + reservationId, null);
                }
                backoff(attempt);
            }
        }

        // 3) 캐시 반영: 잔여 재고 + q, 다시 팔 수 있으니 매진 플래그 해제
        cache.increment(ticketItemId, quantity);
        cache.clearSoldOut(ticketItemId);
        return RestoreResult.RESTORED;
    }

    /** 조건 실패 사유 해석. 충돌(TransactionConflict)만 있으면 null → 재시도 */
    private RestoreResult classify(TransactionCanceledException e, String reservationId, int shardItems) {
        List<CancellationReason> reasons = e.cancellationReasons();
        if (failed(reasons, IDX_DEDUCTION) || failed(reasons, IDX_LOG)) {
            return RestoreResult.ALREADY_RESTORED;
        }
        if (failed(reasons, IDX_RESERVATION)) {
            ReservationStatus status = reservations.findById(reservationId)
                    .map(Reservation::getStatus).orElse(null);
            if (status == ReservationStatus.EXPIRED || status == ReservationStatus.CANCELLED_RESTORED) {
                return RestoreResult.ALREADY_RESTORED;
            }
            return RestoreResult.NOT_RESTORABLE; // PAID, 아직 기한 전 등
        }
        for (int i = IDX_FIRST_STOCK; i < IDX_FIRST_STOCK + shardItems; i++) {
            if (failed(reasons, i)) {
                throw new IllegalStateException("차감했던 재고 샤드가 없습니다. reservationId=" + reservationId);
            }
        }
        return null;
    }

    private static boolean failed(List<CancellationReason> reasons, int idx) {
        return reasons != null && reasons.size() > idx
                && "ConditionalCheckFailed".equals(reasons.get(idx).code());
    }

    private List<TransactWriteItem> buildItems(String reservationId, RestoreReason reason,
                                               String ticketItemId, Map<String, Integer> allocations,
                                               int quantity) {
        String now = Times.now();
        AttributeValue rid = AttributeValue.fromS(reservationId);
        AttributeValue q = AttributeValue.fromN(Integer.toString(quantity));
        AttributeValue nowV = AttributeValue.fromS(now);

        String reservationCondition = "#s = :confirmed";
        if (reason == RestoreReason.EXPIRED) {
            // 결제 기한이 실제로 지났을 때만 만료 (Times 형식이라 문자열 비교 = 시간 비교)
            reservationCondition += " AND #e <= :now";
        }
        TransactWriteItem reservationUpdate = TransactWriteItem.builder().update(Update.builder()
                .tableName(props.tables().reservations())
                .key(Map.of(Attr.RESERVATION_ID, rid))
                .updateExpression("SET #s = :target, #f = :reason, #u = :now")
                .conditionExpression(reservationCondition)
                .expressionAttributeNames(reason == RestoreReason.EXPIRED
                        ? Map.of("#s", Attr.STATUS, "#f", Attr.FAIL_REASON, "#u", Attr.UPDATED_AT,
                                "#e", Attr.EXPIRES_AT)
                        : Map.of("#s", Attr.STATUS, "#f", Attr.FAIL_REASON, "#u", Attr.UPDATED_AT))
                .expressionAttributeValues(Map.of(
                        ":target", AttributeValue.fromS(reason.targetStatus().name()),
                        ":reason", AttributeValue.fromS(reason.name()),
                        ":confirmed", AttributeValue.fromS(ReservationStatus.CONFIRMED.name()),
                        ":now", nowV))
                .build()).build();

        TransactWriteItem deductionUpdate = TransactWriteItem.builder().update(Update.builder()
                .tableName(props.tables().stockDeductions())
                .key(Map.of(Attr.RESERVATION_ID, rid))
                .updateExpression("SET #s = :restored")
                .conditionExpression("#s = :deducted")
                .expressionAttributeNames(Map.of("#s", Attr.STATUS))
                .expressionAttributeValues(Map.of(
                        ":restored", AttributeValue.fromS(RESTORED),
                        ":deducted", AttributeValue.fromS(DEDUCTED)))
                .build()).build();

        TransactWriteItem logPut = TransactWriteItem.builder().put(Put.builder()
                .tableName(props.tables().stockRestoreLogs())
                .item(Map.of(
                        Attr.RESERVATION_ID, rid,
                        Attr.TICKET_ITEM_ID, AttributeValue.fromS(ticketItemId),
                        Attr.RESTORED_QUANTITY, q,
                        Attr.RESTORE_REASON, AttributeValue.fromS(reason.name()),
                        Attr.RESTORED_AT, nowV))
                .conditionExpression("attribute_not_exists(" + Attr.RESERVATION_ID + ")")
                .build()).build();

        // 순서가 중요: classify() 가 이 순서([0]예매 [1]차감기록 [2]이력 [3..]샤드)로 취소 사유를 읽음
        List<TransactWriteItem> items = new ArrayList<>(List.of(reservationUpdate, deductionUpdate, logPut));
        allocations.forEach((shardPk, take) -> items.add(TransactWriteItem.builder().update(Update.builder()
                .tableName(props.tables().ticketStock())
                .key(Map.of(Attr.PK, AttributeValue.fromS(shardPk)))
                .updateExpression("SET #r = #r + :q, #u = :now")
                .conditionExpression("attribute_exists(#pk)")
                .expressionAttributeNames(Map.of("#r", Attr.REMAINING, "#u", Attr.UPDATED_AT, "#pk", Attr.PK))
                .expressionAttributeValues(Map.of(
                        ":q", AttributeValue.fromN(Integer.toString(take)), ":now", nowV))
                .build()).build()));
        return items;
    }

    private static void backoff(int attempt) {
        long maxMillis = 10L * (1L << Math.min(attempt, 5));
        try {
            Thread.sleep(ThreadLocalRandom.current().nextLong(1, maxMillis + 1));
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("재고 복구 중 인터럽트", ie);
        }
    }
}
