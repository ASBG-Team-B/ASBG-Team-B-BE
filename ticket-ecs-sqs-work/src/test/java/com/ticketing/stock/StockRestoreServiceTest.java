package com.ticketing.stock;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.ticketing.infra.dynamo.Attr;
import com.ticketing.infra.dynamo.Times;
import com.ticketing.reservation.domain.ReservationStatus;
import com.ticketing.stock.cache.StockCache;
import com.ticketing.stock.restore.RestoreReason;
import com.ticketing.stock.restore.RestoreResult;
import com.ticketing.stock.restore.StockRestoreService;

import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

class StockRestoreServiceTest extends DynamoTestBase {

    @Autowired
    StockInventoryService inventory;
    @Autowired
    StockService stockService;
    @Autowired
    StockRestoreService restore;
    @Autowired
    StockCache cache;

    @Test
    void 결제_실패로_복구하면_재고와_캐시가_돌아오고_이력이_남는다() {
        String ticket = newTicketId();
        inventory.initialize(ticket, 3, 2);
        String rid = confirmed(ticket, 2);
        assertThat(inventory.sumRemainingFromDb(ticket)).isEqualTo(1);

        RestoreResult result = restore.restore(rid, RestoreReason.PAYMENT_FAILED);

        assertThat(result).isEqualTo(RestoreResult.RESTORED);
        assertThat(statusOf(rid)).isEqualTo(ReservationStatus.CANCELLED_RESTORED);
        assertThat(reservations.findById(rid).orElseThrow().getFailReason()).isEqualTo("PAYMENT_FAILED");
        assertThat(inventory.sumRemainingFromDb(ticket)).isEqualTo(3);
        assertThat(cache.getRemaining(ticket)).contains(3L);
        assertThat(deductionStatus(rid)).isEqualTo("RESTORED");

        Map<String, AttributeValue> log = restoreLog(rid);
        assertThat(log.get(Attr.RESTORE_REASON).s()).isEqualTo("PAYMENT_FAILED");
        assertThat(log.get(Attr.RESTORED_QUANTITY).n()).isEqualTo("2");
    }

    @Test
    void 매진_후_복구되면_매진_플래그가_꺼진다() {
        String ticket = newTicketId();
        inventory.initialize(ticket, 1, 1);
        String first = confirmed(ticket, 1);
        String second = pending(ticket, 1);
        assertThat(stockService.deduct(second, ticket, 1, paymentDeadline())).isEqualTo(DeductResult.SOLD_OUT);
        assertThat(cache.isSoldOut(ticket)).isTrue();

        restore.restore(first, RestoreReason.WORKER_ERROR);

        assertThat(cache.isSoldOut(ticket)).isFalse();
        assertThat(inventory.getRemaining(ticket)).isEqualTo(1);
    }

    @Test
    void 같은_복구_요청이_두_번_와도_재고는_한_번만_늘어난다() {
        String ticket = newTicketId();
        inventory.initialize(ticket, 5, 1);
        String rid = confirmed(ticket, 1);

        assertThat(restore.restore(rid, RestoreReason.PAYMENT_FAILED)).isEqualTo(RestoreResult.RESTORED);
        assertThat(restore.restore(rid, RestoreReason.PAYMENT_FAILED)).isEqualTo(RestoreResult.ALREADY_RESTORED);
        assertThat(restore.restore(rid, RestoreReason.WORKER_ERROR)).isEqualTo(RestoreResult.ALREADY_RESTORED);

        assertThat(inventory.sumRemainingFromDb(ticket)).isEqualTo(5);
    }

    @Test
    void 같은_예매에_복구_요청_20개가_동시에_와도_재고는_한_번만_늘어난다() throws Exception {
        String ticket = newTicketId();
        inventory.initialize(ticket, 5, 1);
        String rid = confirmed(ticket, 1);

        List<RestoreResult> results = runConcurrently(20, () -> restore.restore(rid, RestoreReason.PAYMENT_FAILED));

        assertThat(results).filteredOn(r -> r == RestoreResult.RESTORED).hasSize(1);
        assertThat(results).filteredOn(r -> r == RestoreResult.ALREADY_RESTORED).hasSize(19);
        assertThat(inventory.sumRemainingFromDb(ticket)).isEqualTo(5);
    }

    @Test
    void 결제_기한_전에는_만료_복구가_거절된다() {
        String ticket = newTicketId();
        inventory.initialize(ticket, 5, 1);
        String rid = confirmed(ticket, 1);

        assertThat(restore.restore(rid, RestoreReason.EXPIRED)).isEqualTo(RestoreResult.NOT_RESTORABLE);
        assertThat(statusOf(rid)).isEqualTo(ReservationStatus.CONFIRMED);
        assertThat(inventory.sumRemainingFromDb(ticket)).isEqualTo(4);
    }

    @Test
    void 결제_기한이_지나면_만료_복구되고_그_뒤의_결제는_실패한다() {
        String ticket = newTicketId();
        inventory.initialize(ticket, 5, 1);
        String rid = confirmed(ticket, 1);
        setExpiresAt(rid, Instant.now().minusSeconds(1));

        assertThat(restore.restore(rid, RestoreReason.EXPIRED)).isEqualTo(RestoreResult.RESTORED);
        assertThat(statusOf(rid)).isEqualTo(ReservationStatus.EXPIRED);
        assertThat(reservations.markPaid(rid)).isFalse(); // → 결제 API는 409
        assertThat(inventory.sumRemainingFromDb(ticket)).isEqualTo(5);
    }

    @Test
    void 결제가_끝난_예매는_복구하지_않는다() {
        String ticket = newTicketId();
        inventory.initialize(ticket, 5, 1);
        String rid = confirmed(ticket, 1);
        assertThat(reservations.markPaid(rid)).isTrue();

        assertThat(restore.restore(rid, RestoreReason.PAYMENT_FAILED)).isEqualTo(RestoreResult.NOT_RESTORABLE);
        assertThat(statusOf(rid)).isEqualTo(ReservationStatus.PAID);
        assertThat(inventory.sumRemainingFromDb(ticket)).isEqualTo(4);
    }

    @Test
    void 결제와_만료가_동시에_와도_둘_중_하나만_성공한다() throws Exception {
        String ticket = newTicketId();
        int rounds = 40;
        inventory.initialize(ticket, rounds, 1);
        int stillHeld = 0; // PAID 또는 아직 CONFIRMED → 재고가 빠진 채로 있어야 하는 건수
        int paidCount = 0;
        int expiredCount = 0;
        for (int i = 0; i < rounds; i++) {
            String rid = confirmed(ticket, 1);
            // 결제 기한을 40ms 뒤로 두고, 결제·만료를 각각 0~80ms 사이 무작위 시점에 실행
            // → 기한 전에 도착한 결제는 성공할 수 있고, 기한 뒤에 도착한 만료도 성공할 수 있어 실제로 경쟁함
            setExpiresAt(rid, Instant.now().plusMillis(40));
            long payDelay = ThreadLocalRandom.current().nextLong(0, 81);
            long expireDelay = ThreadLocalRandom.current().nextLong(0, 81);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            Future<Boolean> paid = pool.submit(() -> {
                Thread.sleep(payDelay);
                return reservations.markPaid(rid);
            });
            Future<RestoreResult> expired = pool.submit(() -> {
                Thread.sleep(expireDelay);
                return restore.restore(rid, RestoreReason.EXPIRED);
            });
            boolean paidOk = paid.get(10, TimeUnit.SECONDS);
            RestoreResult expiredResult = expired.get(10, TimeUnit.SECONDS);
            pool.shutdown();

            ReservationStatus finalStatus = statusOf(rid);
            if (paidOk) {
                paidCount++;
                assertThat(expiredResult).isNotEqualTo(RestoreResult.RESTORED); // 둘 다 성공하면 안 됨
                assertThat(finalStatus).isEqualTo(ReservationStatus.PAID);
            } else {
                assertThat(finalStatus).isIn(ReservationStatus.EXPIRED, ReservationStatus.CONFIRMED);
            }
            if (expiredResult == RestoreResult.RESTORED) {
                expiredCount++;
                assertThat(finalStatus).isEqualTo(ReservationStatus.EXPIRED);
            }
            if (finalStatus != ReservationStatus.EXPIRED) {
                stillHeld++;
            }
        }
        System.out.printf("%n[결제·만료 경합] %d회 중 결제 성공 %d, 만료 성공 %d%n%n", rounds, paidCount, expiredCount);

        // 두 경로가 모두 실제로 실행됐는지 (한쪽만 계속 이기면 경합을 검증하지 못한 것)
        assertThat(paidCount).isPositive();
        assertThat(expiredCount).isPositive();
        // PAID 인데 재고가 돌아갔거나, 두 번 복구된 건이 있으면 이 값이 어긋남
        assertThat(inventory.sumRemainingFromDb(ticket)).isEqualTo(rounds - stillHeld);
    }

    @Test
    void 차감된_적_없는_예매는_되돌릴_재고가_없다() {
        String ticket = newTicketId();
        inventory.initialize(ticket, 5, 1);
        String rid = pending(ticket, 1);

        assertThat(restore.restore(rid, RestoreReason.WORKER_ERROR)).isEqualTo(RestoreResult.NOTHING_TO_RESTORE);
        assertThat(inventory.sumRemainingFromDb(ticket)).isEqualTo(5);
    }

    @Test
    void 샤드가_여러_개면_차감했던_샤드로_정확히_되돌린다() {
        String ticket = newTicketId();
        inventory.initialize(ticket, 8, 4); // 샤드마다 2장
        String rid = confirmed(ticket, 1);
        Map<String, AttributeValue> allocations = allocationsOf(rid);
        assertThat(allocations).hasSize(1);
        String shardPk = allocations.keySet().iterator().next();
        assertThat(shardRemaining(shardPk)).isEqualTo(1);

        restore.restore(rid, RestoreReason.PAYMENT_FAILED);

        assertThat(shardRemaining(shardPk)).isEqualTo(2);
    }

    @Test
    void 여러_샤드에서_나눠_뺀_예매는_각_샤드로_나눠_되돌린다() {
        String ticket = newTicketId();
        inventory.initialize(ticket, 4, 4); // 샤드마다 1장
        String rid = confirmed(ticket, 3);  // 한 샤드로는 부족 → 3개 샤드에서 1장씩
        assertThat(allocationsOf(rid)).hasSize(3);
        assertThat(inventory.sumRemainingFromDb(ticket)).isEqualTo(1);

        assertThat(restore.restore(rid, RestoreReason.PAYMENT_FAILED)).isEqualTo(RestoreResult.RESTORED);

        for (int i = 0; i < 4; i++) {
            assertThat(shardRemaining(Attr.shardPk(ticket, i))).isEqualTo(1); // 모든 샤드가 원래대로
        }
        assertThat(restoreLog(rid).get(Attr.RESTORED_QUANTITY).n()).isEqualTo("3");
    }

    // ---- helpers ----

    private String confirmed(String ticket, int quantity) {
        String rid = pending(ticket, quantity);
        assertThat(stockService.deduct(rid, ticket, quantity, paymentDeadline())).isEqualTo(DeductResult.CONFIRMED);
        return rid;
    }

    private void setExpiresAt(String rid, Instant at) {
        dynamo.updateItem(b -> b.tableName(props.tables().reservations())
                .key(Map.of(Attr.RESERVATION_ID, AttributeValue.fromS(rid)))
                .updateExpression("SET #e = :e")
                .expressionAttributeNames(Map.of("#e", Attr.EXPIRES_AT))
                .expressionAttributeValues(Map.of(":e", AttributeValue.fromS(Times.format(at)))));
    }

    private Map<String, AttributeValue> allocationsOf(String rid) {
        return dynamo.getItem(b -> b.tableName(props.tables().stockDeductions())
                .key(Map.of(Attr.RESERVATION_ID, AttributeValue.fromS(rid)))
                .consistentRead(true)).item().get(Attr.ALLOCATIONS).m();
    }

    private String deductionStatus(String rid) {
        return dynamo.getItem(b -> b.tableName(props.tables().stockDeductions())
                .key(Map.of(Attr.RESERVATION_ID, AttributeValue.fromS(rid)))
                .consistentRead(true)).item().get(Attr.STATUS).s();
    }

    private Map<String, AttributeValue> restoreLog(String rid) {
        return dynamo.getItem(b -> b.tableName(props.tables().stockRestoreLogs())
                .key(Map.of(Attr.RESERVATION_ID, AttributeValue.fromS(rid)))
                .consistentRead(true)).item();
    }

    private static <T> List<T> runConcurrently(int n, Callable<T> task) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(n);
        List<Future<T>> futures = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            futures.add(pool.submit(task));
        }
        List<T> results = new ArrayList<>();
        for (Future<T> f : futures) {
            results.add(f.get(1, TimeUnit.MINUTES));
        }
        pool.shutdown();
        return results;
    }
}
