package com.ticketing.stock.restore;

/**
 * 재고 복구 결과. 어떤 값이든 Lambda 는 메시지를 정상 처리(삭제)하면 됩니다.
 * 다시 시도해야 하는 경우에만 RetryableStockException 을 던집니다.
 */
public enum RestoreResult {
    /** 재고를 되돌리고 예매를 EXPIRED / CANCELLED_RESTORED 로 바꿈 */
    RESTORED,
    /** 이미 복구된 예매 (같은 이벤트가 두 번 온 경우 등). 재고는 다시 늘리지 않음 */
    ALREADY_RESTORED,
    /** 복구하면 안 되는 상태 (이미 PAID, 아직 결제 기한 전, CONFIRMED 가 아님 등) */
    NOT_RESTORABLE,
    /** 재고가 차감된 적 없는 예매 (PENDING, SOLD_OUT 등) → 되돌릴 재고 없음 */
    NOTHING_TO_RESTORE
}
