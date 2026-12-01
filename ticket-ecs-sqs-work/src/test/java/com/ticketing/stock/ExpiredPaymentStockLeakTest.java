package com.ticketing.stock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.ticketing.common.exception.BusinessException;
import com.ticketing.reservation.domain.ReservationStatus;
import com.ticketing.reservation.service.ReservationLifecycleService;
import com.ticketing.stock.restore.RestoreReason;
import com.ticketing.stock.restore.RestoreResult;
import com.ticketing.stock.restore.StockRestoreService;

/**
 * 재현: 결제 기한이 지난 예매에 결제(POST /api/reservations/{id}/pay)를 시도하면 재고가 영영 돌아오지 않는다.
 *
 * <p>ReservationLifecycleService.pay() 는 기한이 지난 예매를 transitionStatus(CONFIRMED → EXPIRED) 로 상태만 바꾸고
 * 재고는 복구하지 않습니다. 그 뒤 만료 API·스케줄러가 restore(EXPIRED) 를 불러도 예매가 이미 EXPIRED 라
 * ALREADY_RESTORED 로 끝나므로, 차감된 재고는 다시 팔 수 없게 됩니다.</p>
 */
class ExpiredPaymentStockLeakTest extends DynamoTestBase {

    @Autowired
    StockInventoryService inventory;
    @Autowired
    StockService stockService;
    @Autowired
    StockRestoreService restore;
    @Autowired
    ReservationLifecycleService lifecycle;

    /*
     * 2026-12-01 실행 결과: restore 결과 ALREADY_RESTORED, 잔여 재고 0 (기대 1) → 실패로 재현됨.
     * 수정 방향(수아 님과 협의): pay() 에서 기한이 지났으면 상태만 바꾸지 말고 recovery.recover(id, EXPIRED) 로
     * 재고 복구와 함께 만료시키고, 결제 자체는 DynamoDB 모드에서 markPaid()(기한·상태를 한 번에 확인)를 쓰기.
     * 수정이 들어가면 @Disabled 를 지워 회귀 테스트로 사용.
     */
    @Disabled("재현 테스트: ReservationLifecycleService.pay() 수정 후 활성화 (만료 결제 시 재고 누락)")
    @Test
    void 기한이_지난_예매에_결제를_시도해도_재고는_돌아와야_한다() {
        String ticket = newTicketId();
        inventory.initialize(ticket, 1, 1);
        String rid = pending(ticket, 1);
        String userId = reservations.findById(rid).orElseThrow().getUserId();
        Instant alreadyPassed = Instant.now().minus(Duration.ofSeconds(1));
        assertThat(stockService.deduct(rid, ticket, 1, alreadyPassed)).isEqualTo(DeductResult.CONFIRMED);
        assertThat(inventory.sumRemainingFromDb(ticket)).isZero();

        // 사용자가 기한이 지난 뒤 결제 버튼을 누름 → 409 (여기까지는 의도대로)
        assertThatThrownBy(() -> lifecycle.pay(userId, rid)).isInstanceOf(BusinessException.class);
        assertThat(statusOf(rid)).isEqualTo(ReservationStatus.EXPIRED);

        // 스케줄러/관리자가 만료 복구를 부름
        RestoreResult result = restore.restore(rid, RestoreReason.EXPIRED);

        assertThat(inventory.sumRemainingFromDb(ticket))
                .as("만료된 예매의 재고 1장은 다시 팔 수 있어야 함 (restore 결과: %s)", result)
                .isEqualTo(1);
    }
}
