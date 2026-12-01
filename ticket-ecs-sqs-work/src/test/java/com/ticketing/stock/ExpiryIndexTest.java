package com.ticketing.stock;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.ticketing.reservation.domain.ReservationStatus;
import com.ticketing.stock.restore.RestoreReason;
import com.ticketing.stock.restore.RestoreResult;
import com.ticketing.stock.restore.StockRestoreService;

/**
 * 만료 스케줄러용 GSI(status-expires_at-index)와 DynamoReservationRepository.findExpiredConfirmedIds.
 * 다른 테스트가 남긴 예매도 같은 테이블에 있으므로, 이 테스트가 만든 ID 가 들어 있는지/없는지로만 확인합니다.
 */
class ExpiryIndexTest extends DynamoTestBase {

    @Autowired
    StockInventoryService inventory;
    @Autowired
    StockService stockService;
    @Autowired
    StockRestoreService restore;

    @Test
    void 기한이_지난_CONFIRMED만_찾고_결제됐거나_기한_전인_예매는_빠진다() {
        String ticket = newTicketId();
        inventory.initialize(ticket, 10, 2);
        Instant now = Instant.now();

        String expired = confirmed(ticket, now.minus(Duration.ofMinutes(1)));
        String notYet = confirmed(ticket, now.plus(Duration.ofMinutes(10)));
        String paid = confirmed(ticket, now.plus(Duration.ofMinutes(10)));
        assertThat(reservations.markPaid(paid)).isTrue();
        String stillPending = pending(ticket, 1);

        List<String> found = reservations.findExpiredConfirmedIds(now, 1000);
        assertThat(found).contains(expired).doesNotContain(notYet, paid, stillPending);

        // 20분 뒤 기준으로 보면 기한 전이던 예매도 잡히지만, 결제된 예매는 여전히 빠짐
        List<String> later = reservations.findExpiredConfirmedIds(now.plus(Duration.ofMinutes(20)), 1000);
        assertThat(later).contains(expired, notYet).doesNotContain(paid);
    }

    @Test
    void 기한이_오래된_순으로_나오고_limit_만큼만_돌려준다() {
        String ticket = newTicketId();
        inventory.initialize(ticket, 10, 1);
        Instant now = Instant.now();
        String oldest = confirmed(ticket, now.minus(Duration.ofMinutes(3)));
        String middle = confirmed(ticket, now.minus(Duration.ofMinutes(2)));
        String newest = confirmed(ticket, now.minus(Duration.ofMinutes(1)));

        List<String> mine = reservations.findExpiredConfirmedIds(now, 1000).stream()
                .filter(id -> List.of(oldest, middle, newest).contains(id))
                .toList();
        assertThat(mine).containsExactly(oldest, middle, newest);

        assertThat(reservations.findExpiredConfirmedIds(now, 2)).hasSize(2);
    }

    @Test
    void 찾은_예매를_만료_복구하면_인덱스에서_빠지고_재고가_돌아온다() {
        String ticket = newTicketId();
        inventory.initialize(ticket, 1, 1);
        Instant now = Instant.now();
        String expired = confirmed(ticket, now.minus(Duration.ofSeconds(30)));
        assertThat(inventory.sumRemainingFromDb(ticket)).isZero();

        // 스케줄러가 할 일: 찾고 → restore(EXPIRED)
        for (String id : reservations.findExpiredConfirmedIds(now, 1000)) {
            if (id.equals(expired)) {
                assertThat(restore.restore(id, RestoreReason.EXPIRED)).isEqualTo(RestoreResult.RESTORED);
            }
        }

        assertThat(statusOf(expired)).isEqualTo(ReservationStatus.EXPIRED);
        assertThat(inventory.sumRemainingFromDb(ticket)).isEqualTo(1);
        assertThat(reservations.findExpiredConfirmedIds(now, 1000)).doesNotContain(expired);
    }

    /** 재고 1장을 차감해 결제 기한이 deadline 인 CONFIRMED 예매를 만듦 */
    private String confirmed(String ticket, Instant deadline) {
        String rid = pending(ticket, 1);
        assertThat(stockService.deduct(rid, ticket, 1, deadline)).isEqualTo(DeductResult.CONFIRMED);
        return rid;
    }
}
