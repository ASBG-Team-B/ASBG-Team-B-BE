package com.ticketing.reservation.domain;

public enum ReservationStatus {
    PENDING, CONFIRMED, PAID, EXPIRED, CANCELLED_RESTORED, FAILED;

    /** PATCH 허용 전이: 재고가 걸리지 않는 것만 */
    public boolean canPatchTo(ReservationStatus to) {
        return this == PENDING && to == FAILED;
    }

    public static String guideFor(ReservationStatus to) {
        return switch (to) {
            case EXPIRED -> "만료는 POST /expire 를 사용하세요.";
            case CANCELLED_RESTORED -> "취소는 DELETE /reservations/{id} 를 사용하세요.";
            case FAILED -> "재고 복구가 필요한 실패 건은 POST /restore 를 사용하세요.";
            default -> "허용되지 않는 상태 전이입니다.";
        };
    }
}
