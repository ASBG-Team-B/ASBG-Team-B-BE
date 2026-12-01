package com.ticketing.stock;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;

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

        List<Callable<RestoreResult>> tasks = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            tasks.add(() -> retryUntilDone(() -> restore.restore(rid, RestoreReason.PAYMENT_FAILED)));
        }
        List<RestoreResult> results = runConcurrently(tasks, 20);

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

    // ---- 결제·만료 동시 발생: 무작위 대기 대신 CountDownLatch 로 "같은 순간에 출발"시켜 결과가 항상 같게 ----

    @Test
    void 기한_전에_결제와_만료가_동시에_오면_결제만_성공한다() throws Exception {
        String ticket = newTicketId();
        inventory.initialize(ticket, 5, 1);
        String rid = confirmed(ticket, 1); // 기한 = 지금 + 10분

        Race race = payAndExpireTogether(rid);

        assertThat(race.paid()).isTrue();
        assertThat(race.expired()).isEqualTo(RestoreResult.NOT_RESTORABLE);
        assertThat(statusOf(rid)).isEqualTo(ReservationStatus.PAID);
        assertThat(inventory.sumRemainingFromDb(ticket)).isEqualTo(4); // 재고는 결제된 채로 빠져 있음
    }

    @Test
    void 기한_후에_결제와_만료가_동시에_오면_만료만_성공한다() throws Exception {
        String ticket = newTicketId();
        inventory.initialize(ticket, 5, 1);
        String rid = confirmed(ticket, 1);
        setExpiresAt(rid, Instant.now().minusSeconds(1));

        Race race = payAndExpireTogether(rid);

        assertThat(race.paid()).isFalse(); // → 결제 API는 409
        assertThat(race.expired()).isEqualTo(RestoreResult.RESTORED);
        assertThat(statusOf(rid)).isEqualTo(ReservationStatus.EXPIRED);
        assertThat(inventory.sumRemainingFromDb(ticket)).isEqualTo(5);
    }

    /**
     * 기한 바로 근처에서 동시에 출발: 어느 쪽이 이기는지는 정하지 않고(타이밍에 따라 다름),
     * "둘 다 성공하는 일은 없고 재고가 결과와 정확히 맞는다"만 확인합니다.
     */
    @Test
    void 기한_경계에서_결제와_만료가_동시에_와도_둘_다_성공하지는_않는다() throws Exception {
        String ticket = newTicketId();
        int rounds = 20;
        inventory.initialize(ticket, rounds, 1);
        int stillHeld = 0; // PAID 또는 아직 CONFIRMED → 재고가 빠진 채로 있어야 하는 건수
        for (int i = 0; i < rounds; i++) {
            String rid = confirmed(ticket, 1);
            setExpiresAt(rid, Instant.now().plusMillis(5));

            Race race = payAndExpireTogether(rid);

            ReservationStatus finalStatus = statusOf(rid);
            assertThat(race.paid() && race.expired() == RestoreResult.RESTORED).isFalse();
            if (race.paid()) {
                assertThat(finalStatus).isEqualTo(ReservationStatus.PAID);
            }
            if (race.expired() == RestoreResult.RESTORED) {
                assertThat(finalStatus).isEqualTo(ReservationStatus.EXPIRED);
            }
            if (finalStatus != ReservationStatus.EXPIRED) {
                stillHeld++;
            }
        }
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

    private record Race(boolean paid, RestoreResult expired) {
    }

    /** 결제(markPaid)와 만료 복구(restore EXPIRED)를 CountDownLatch 로 같은 순간에 출발시킴 */
    private Race payAndExpireTogether(String rid) throws Exception {
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        List<Callable<Object>> tasks = List.of(
                () -> {
                    ready.countDown();
                    go.await();
                    return reservations.markPaid(rid);
                },
                () -> {
                    ready.countDown();
                    go.await();
                    return restore.restore(rid, RestoreReason.EXPIRED);
                },
                () -> {
                    ready.await(); // 두 작업이 모두 출발선에 선 뒤
                    go.countDown(); // 동시에 출발
                    return null;
                });
        List<Object> results = runConcurrently(tasks, 3);
        return new Race((Boolean) results.get(0), (RestoreResult) results.get(1));
    }
}
