package com.ticketing.stock.restore;

import com.ticketing.reservation.domain.ReservationStatus;

/**
 * 재고 복구 사유와, 복구 후 예매가 바뀌는 상태. (ERD ② stock_restore_logs.restore_reason)
 */
public enum RestoreReason {
    /** 결제 기한 초과 → EXPIRED. expires_at 이 지난 경우에만 복구 */
    EXPIRED(ReservationStatus.EXPIRED),
    /** 결제 실패 → CANCELLED_RESTORED */
    PAYMENT_FAILED(ReservationStatus.CANCELLED_RESTORED),
    /** 후속 처리 중 오류 → CANCELLED_RESTORED */
    WORKER_ERROR(ReservationStatus.CANCELLED_RESTORED);

    private final ReservationStatus targetStatus;

    RestoreReason(ReservationStatus targetStatus) {
        this.targetStatus = targetStatus;
    }

    public ReservationStatus targetStatus() {
        return targetStatus;
    }
}
