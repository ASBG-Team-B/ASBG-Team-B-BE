package com.ticketing.stock;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.ticketing.infra.dynamo.Attr;
import com.ticketing.reservation.domain.ReservationStatus;
import com.ticketing.stock.cache.StockCache;
import com.ticketing.stock.metrics.StockMetrics;
import com.ticketing.stock.restore.RestoreReason;
import com.ticketing.stock.restore.RestoreResult;
import com.ticketing.stock.restore.StockRestoreService;

import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException;

/**
 * 코드래빗 지적 재현: 샤드를 하나씩 시도하는 동안 재고가 복구되면, 모든 시도가 실패했어도 재고는 남아 있다.
 * 이때 매진(FAILED)으로 처리하면 안 되고, 스냅샷으로 다시 확인해 차감해야 한다.
 *
 * <p>무작위 타이밍 대신 DynamoDB 호출을 가로채서 "마지막 샤드 시도가 실패한 직후"에 복구를 끼워 넣어
 * 항상 같은 순서로 재현합니다.</p>
 */
class SoldOutDecisionRaceTest extends DynamoTestBase {

    @Autowired
    StockInventoryService inventory;
    @Autowired
    StockService stockService;
    @Autowired
    StockRestoreService restore;
    @Autowired
    StockCache cache;

    @Test
    void 샤드를_하나씩_시도하는_사이_재고가_복구되면_매진이_아니라_차감에_성공한다() {
        String ticket = newTicketId();
        inventory.initialize(ticket, 2, 2); // [1, 1]
        String first = pending(ticket, 1);
        String second = pending(ticket, 1);
        assertThat(stockService.deduct(first, ticket, 1, paymentDeadline())).isEqualTo(DeductResult.CONFIRMED);
        assertThat(stockService.deduct(second, ticket, 1, paymentDeadline())).isEqualTo(DeductResult.CONFIRMED);
        assertThat(inventory.sumRemainingFromDb(ticket)).isZero(); // [0, 0]

        String third = pending(ticket, 1);
        int shardCount = 2;
        // 1장 요청이 샤드 2개를 모두 시도해 실패한 "직후"에, 첫 예매가 결제 실패로 복구되어 1장이 돌아옴
        DeductResult result = deductWithRestoreAfterFailures(third, ticket, shardCount, () ->
                assertThat(restore.restore(first, RestoreReason.PAYMENT_FAILED)).isEqualTo(RestoreResult.RESTORED));

        assertThat(result).isEqualTo(DeductResult.CONFIRMED); // 재고가 1장 남아 있었으므로 매진이 아님
        assertThat(statusOf(third)).isEqualTo(ReservationStatus.CONFIRMED);
        assertThat(inventory.sumRemainingFromDb(ticket)).isZero(); // 복구된 1장을 이번 예매가 가져감
        for (int i = 0; i < shardCount; i++) {
            assertThat(shardRemaining(Attr.shardPk(ticket, i))).isGreaterThanOrEqualTo(0);
        }
    }

    @Test
    void 샤드가_하나여도_시도_직후_복구된_재고를_놓치지_않는다() {
        String ticket = newTicketId();
        inventory.initialize(ticket, 1, 1);
        String first = pending(ticket, 1);
        assertThat(stockService.deduct(first, ticket, 1, paymentDeadline())).isEqualTo(DeductResult.CONFIRMED);

        String second = pending(ticket, 1);
        DeductResult result = deductWithRestoreAfterFailures(second, ticket, 1, () ->
                restore.restore(first, RestoreReason.WORKER_ERROR));

        assertThat(result).isEqualTo(DeductResult.CONFIRMED);
        assertThat(statusOf(second)).isEqualTo(ReservationStatus.CONFIRMED);
    }

    @Test
    void 다시_확인해도_재고가_없으면_그때만_매진이다() {
        String ticket = newTicketId();
        inventory.initialize(ticket, 1, 2); // [1, 0]
        String first = pending(ticket, 1);
        assertThat(stockService.deduct(first, ticket, 1, paymentDeadline())).isEqualTo(DeductResult.CONFIRMED);

        String second = pending(ticket, 1);
        DeductResult result = deductWithRestoreAfterFailures(second, ticket, 2, () -> {
            // 실패 직후 아무 일도 일어나지 않음 → 진짜 매진
        });

        assertThat(result).isEqualTo(DeductResult.SOLD_OUT);
        assertThat(statusOf(second)).isEqualTo(ReservationStatus.FAILED);
        assertThat(reservations.findById(second).orElseThrow().getFailReason()).isEqualTo("SOLD_OUT");
        assertThat(cache.isSoldOut(ticket)).isTrue();
    }

    /**
     * 차감 트랜잭션이 {@code failuresBeforeHook} 번 조건 실패로 취소된 직후 {@code hook} 을 한 번 실행하는
     * DynamoDB 클라이언트로 DynamoStockService 를 만들어 deduct 를 호출합니다.
     * (hook 안의 복구는 원래 클라이언트를 쓰므로 가로채지지 않음)
     */
    private DeductResult deductWithRestoreAfterFailures(String rid, String ticket, int failuresBeforeHook,
                                                        Runnable hook) {
        AtomicInteger failures = new AtomicInteger();
        AtomicBoolean fired = new AtomicBoolean();
        DynamoDbClient intercepting = (DynamoDbClient) Proxy.newProxyInstance(
                DynamoDbClient.class.getClassLoader(),
                new Class<?>[] {DynamoDbClient.class},
                (proxy, method, args) -> {
                    try {
                        return method.invoke(dynamo, args);
                    } catch (InvocationTargetException e) {
                        Throwable cause = e.getCause();
                        if (method.getName().equals("transactWriteItems")
                                && cause instanceof TransactionCanceledException
                                && failures.incrementAndGet() == failuresBeforeHook
                                && fired.compareAndSet(false, true)) {
                            hook.run();
                        }
                        throw cause;
                    }
                });
        DynamoStockService service = new DynamoStockService(intercepting, inventory, reservations, cache, props,
                new StockMetrics());
        DeductResult result = service.deduct(rid, ticket, 1, paymentDeadline());
        assertThat(fired).as("재현용 복구가 실제로 끼어들었는지").isTrue();
        return result;
    }
}
