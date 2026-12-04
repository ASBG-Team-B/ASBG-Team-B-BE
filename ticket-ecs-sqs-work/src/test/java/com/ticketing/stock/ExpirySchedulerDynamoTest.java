package com.ticketing.stock;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.Callable;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;

import com.ticketing.reservation.domain.ReservationStatus;
import com.ticketing.stock.restore.ExpiryScheduler;
import com.ticketing.stock.restore.ExpiryScheduler.ExpiryRunResult;
import com.ticketing.stock.restore.StockRestoreService;

/**
 * 만료 스케줄러를 DynamoDB Local 에서 실제로 돌려 봅니다.
 * 다른 테스트가 남긴 만료 예매도 같이 처리될 수 있으므로, 개수 대신 이 테스트가 만든 예매·티켓만 확인합니다.
 */
class ExpirySchedulerDynamoTest extends DynamoTestBase {

    @Autowired
    StockInventoryService inventory;
    @Autowired
    StockService stockService;
    @Autowired
    StockRestoreService restore;
    @Autowired
    ApplicationContext context;

    @Test
    void 기본값이면_스케줄러가_꺼져_있다() {
        // ticketing.expiry.enabled 기본 false → API 태스크에서는 돌지 않음
        assertThat(context.getBeansOfType(ExpiryScheduler.class)).isEmpty();
    }

    @Test
    void 기한이_지난_예매만_만료되고_재고가_돌아온다() {
        String ticket = newTicketId();
        inventory.initialize(ticket, 3, 2);
        Instant now = Instant.now();
        String expired = confirmed(ticket, now.minus(Duration.ofMinutes(1)));
        String notYet = confirmed(ticket, now.plus(Duration.ofMinutes(10)));
        String paid = confirmed(ticket, now.plus(Duration.ofMinutes(10)));
        assertThat(reservations.markPaid(paid)).isTrue();
        assertThat(inventory.sumRemainingFromDb(ticket)).isZero();

        ExpiryRunResult result = scheduler().runOnce(Instant.now());

        assertThat(result.restored()).isGreaterThanOrEqualTo(1);
        assertThat(result.failed()).isZero();
        assertThat(statusOf(expired)).isEqualTo(ReservationStatus.EXPIRED);
        assertThat(statusOf(notYet)).isEqualTo(ReservationStatus.CONFIRMED);
        assertThat(statusOf(paid)).isEqualTo(ReservationStatus.PAID);
        assertThat(inventory.sumRemainingFromDb(ticket)).isEqualTo(1); // 만료된 1장만 돌아옴
    }

    @Test
    void 다시_돌려도_이미_만료된_예매는_다시_찾지_않는다() {
        String ticket = newTicketId();
        inventory.initialize(ticket, 1, 1);
        String expired = confirmed(ticket, Instant.now().minus(Duration.ofSeconds(30)));

        scheduler().runOnce(Instant.now());
        scheduler().runOnce(Instant.now());

        assertThat(statusOf(expired)).isEqualTo(ReservationStatus.EXPIRED);
        assertThat(inventory.sumRemainingFromDb(ticket)).isEqualTo(1); // 두 번 돌아도 1장만 복구
    }

    @Test
    void 워커_두_대가_동시에_돌아도_재고는_한_번만_복구된다() throws Exception {
        String ticket = newTicketId();
        inventory.initialize(ticket, 5, 2);
        Instant deadline = Instant.now().minus(Duration.ofMinutes(1));
        List<String> expired = List.of(
                confirmed(ticket, deadline), confirmed(ticket, deadline), confirmed(ticket, deadline),
                confirmed(ticket, deadline), confirmed(ticket, deadline));
        assertThat(inventory.sumRemainingFromDb(ticket)).isZero();

        ExpiryScheduler workerA = scheduler();
        ExpiryScheduler workerB = scheduler();
        List<Callable<ExpiryRunResult>> runs = List.of(
                () -> workerA.runOnce(Instant.now()),
                () -> workerB.runOnce(Instant.now()));
        runConcurrently(runs, 2);

        // 쓰기 충돌로 못 한 건이 있으면 다음 주기처럼 한 번 더
        scheduler().runOnce(Instant.now());

        for (String id : expired) {
            assertThat(statusOf(id)).isEqualTo(ReservationStatus.EXPIRED);
        }
        assertThat(inventory.sumRemainingFromDb(ticket)).isEqualTo(5); // 5장보다 많아지면 이중 복구
    }

    /** 스프링 빈은 꺼져 있으므로 테스트에서 직접 만듦. 다른 테스트가 남긴 건까지 넉넉히 처리하도록 큰 배치 */
    private ExpiryScheduler scheduler() {
        return new ExpiryScheduler(reservations, restore, 1000);
    }

    /** 재고 1장을 차감해 결제 기한이 deadline 인 CONFIRMED 예매를 만듦 */
    private String confirmed(String ticket, Instant deadline) {
        String rid = pending(ticket, 1);
        assertThat(stockService.deduct(rid, ticket, 1, deadline)).isEqualTo(DeductResult.CONFIRMED);
        return rid;
    }
}
