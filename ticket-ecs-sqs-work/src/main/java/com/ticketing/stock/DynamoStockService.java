package com.ticketing.stock;

import java.time.Instant;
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
 * <h3>한 번의 TransactWriteItems 로 세 가지를 동시에 (전부 성공 or 전부 실패)</h3>
 * <ol>
 *   <li>[0] ⑤ stock_deductions Put, 조건 attribute_not_exists(reservation_id) → 같은 예매 중복 차감 방지(멱등성)</li>
 *   <li>[1] ④ ticket_stock 샤드 Update, remaining = remaining - q, 조건 remaining >= q → 초과 판매 방지</li>
 *   <li>[2] ① reservations Update, PENDING → CONFIRMED (+expires_at), 조건 status = PENDING → 상태 꼬임 방지</li>
 * </ol>
 *
 * <h3>샤드 선택</h3>
 * 무작위 샤드부터 시작해 실패하면 다음 샤드로 넘어갑니다. 모든 샤드가 재고 부족일 때만 FAILED(fail_reason=SOLD_OUT) 입니다.
 * 매진 처리는 재고를 건드리지 않으므로 별도의 조건부 쓰기(status = PENDING)로 해도 정합성이 유지됩니다.
 */
@Service
@ConditionalOnProperty(name = "ticketing.storage", havingValue = TicketingProperties.DYNAMODB)
public class DynamoStockService implements StockService {

    private static final Logger log = LoggerFactory.getLogger(DynamoStockService.class);

    public static final String FAIL_REASON_SOLD_OUT = "SOLD_OUT";

    private static final int IDX_DEDUCTION = 0;
    private static final int IDX_STOCK = 1;
    private static final int IDX_RESERVATION = 2;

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

        for (int offset = 0; offset < shardCount; offset++) {
            int shardNo = (start + offset) % shardCount;
            ShardAttempt attempt = tryShardWithRetry(reservationId, ticketItemId, quantity, shardNo, expiresAt);
            switch (attempt) {
                case SUCCESS -> {
                    cache.decrement(ticketItemId, quantity);
                    return DeductResult.CONFIRMED;
                }
                case ALREADY_DEDUCTED -> {
                    return DeductResult.ALREADY_PROCESSED;
                }
                case RESERVATION_NOT_PENDING -> {
                    return reservations.findById(reservationId).isPresent()
                            ? DeductResult.ALREADY_PROCESSED
                            : DeductResult.RESERVATION_NOT_FOUND;
                }
                case INSUFFICIENT -> {
                    // 이 샤드는 재고 부족 → 다음 샤드
                }
                case CONTENDED -> anyContended = true; // 충돌만 계속됨 → 일단 다음 샤드
            }
        }
        if (anyContended) {
            // 재고가 남았을 수도 있는 샤드가 있으므로 매진으로 확정하지 않음 → 메시지 재전달로 다시 시도
            throw new RetryableStockException(
                    "샤드 쓰기 충돌이 계속되어 나중에 다시 시도합니다. reservationId=" + reservationId, null);
        }
        return handleAllShardsInsufficient(reservationId, ticketItemId);
    }

    private DeductResult handleAllShardsInsufficient(String reservationId, String ticketItemId) {
        boolean changed = reservations.transitionStatus(reservationId, ReservationStatus.PENDING,
                ReservationStatus.FAILED, null, FAIL_REASON_SOLD_OUT);

        // 진짜 0장인지 DynamoDB로 확인한 뒤에만 매진 플래그를 켬
        // (2장 요청인데 샤드마다 1장씩 남은 경우 등은 매진이 아님)
        long remaining = inventory.sumRemainingFromDb(ticketItemId);
        cache.setRemaining(ticketItemId, remaining);
        if (remaining == 0) {
            cache.markSoldOut(ticketItemId);
        }
        if (changed) {
            return DeductResult.SOLD_OUT;
        }
        return reservations.findById(reservationId).isPresent()
                ? DeductResult.ALREADY_PROCESSED
                : DeductResult.RESERVATION_NOT_FOUND;
    }

    /** TransactionConflict(다른 요청과 같은 아이템을 동시에 수정) 일 때만 짧게 쉬고 같은 샤드 재시도 */
    private ShardAttempt tryShardWithRetry(String reservationId, String ticketItemId, int quantity, int shardNo,
                                           Instant expiresAt) {
        int maxRetries = props.stock().maxConflictRetries();
        for (int attempt = 0; ; attempt++) {
            try {
                dynamo.transactWriteItems(b -> b.transactItems(
                        buildItems(reservationId, ticketItemId, quantity, shardNo, expiresAt)));
                return ShardAttempt.SUCCESS;
            } catch (TransactionCanceledException e) {
                ShardAttempt reason = classify(e);
                if (reason != null) {
                    return reason;
                }
                if (attempt >= maxRetries) {
                    log.debug("샤드 충돌 재시도 초과 reservationId={} shard={}", reservationId, shardNo);
                    return ShardAttempt.CONTENDED;
                }
                backoff(attempt);
            }
        }
    }

    /**
     * 취소 사유 해석. CancellationReasons 는 요청 순서대로 [0]차감기록 [1]재고 [2]예매 의 결과를 줍니다.
     * 조건 실패가 아니라 충돌(TransactionConflict)만 있으면 null → 재시도
     */
    private static ShardAttempt classify(TransactionCanceledException e) {
        List<CancellationReason> reasons = e.cancellationReasons();
        if (failed(reasons, IDX_DEDUCTION)) {
            return ShardAttempt.ALREADY_DEDUCTED;
        }
        if (failed(reasons, IDX_RESERVATION)) {
            return ShardAttempt.RESERVATION_NOT_PENDING;
        }
        if (failed(reasons, IDX_STOCK)) {
            return ShardAttempt.INSUFFICIENT;
        }
        return null;
    }

    private static boolean failed(List<CancellationReason> reasons, int idx) {
        return reasons != null && reasons.size() > idx
                && "ConditionalCheckFailed".equals(reasons.get(idx).code());
    }

    private List<TransactWriteItem> buildItems(String reservationId, String ticketItemId, int quantity, int shardNo,
                                               Instant expiresAt) {
        String nowStr = Times.now();
        String shardPk = Attr.shardPk(ticketItemId, shardNo);
        AttributeValue q = AttributeValue.fromN(Integer.toString(quantity));

        TransactWriteItem deductionPut = TransactWriteItem.builder().put(Put.builder()
                .tableName(props.tables().stockDeductions())
                .item(Map.of(
                        Attr.RESERVATION_ID, AttributeValue.fromS(reservationId),
                        Attr.TICKET_ITEM_ID, AttributeValue.fromS(ticketItemId),
                        Attr.SHARD_PK, AttributeValue.fromS(shardPk),
                        Attr.QUANTITY, q,
                        Attr.STATUS, AttributeValue.fromS("DEDUCTED"),
                        Attr.CREATED_AT, AttributeValue.fromS(nowStr)))
                .conditionExpression("attribute_not_exists(" + Attr.RESERVATION_ID + ")")
                .build()).build();

        TransactWriteItem stockUpdate = TransactWriteItem.builder().update(Update.builder()
                .tableName(props.tables().ticketStock())
                .key(Map.of(Attr.PK, AttributeValue.fromS(shardPk)))
                .updateExpression("SET #r = #r - :q, #u = :now")
                .conditionExpression("#r >= :q")
                .expressionAttributeNames(Map.of("#r", Attr.REMAINING, "#u", Attr.UPDATED_AT))
                .expressionAttributeValues(Map.of(":q", q, ":now", AttributeValue.fromS(nowStr)))
                .build()).build();

        TransactWriteItem reservationUpdate = TransactWriteItem.builder().update(Update.builder()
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
                        ":now", AttributeValue.fromS(nowStr)))
                .build()).build();

        // 순서가 중요: classify() 가 이 순서(0,1,2)로 취소 사유를 읽음
        return List.of(deductionPut, stockUpdate, reservationUpdate);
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

    private enum ShardAttempt {
        SUCCESS, INSUFFICIENT, CONTENDED, ALREADY_DEDUCTED, RESERVATION_NOT_PENDING
    }
}
