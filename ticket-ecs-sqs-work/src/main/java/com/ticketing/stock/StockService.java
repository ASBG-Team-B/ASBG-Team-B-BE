package com.ticketing.stock;

import java.time.Instant;

public interface StockService {
    /**
     * 재고 차감 + 예매 PENDING→CONFIRMED(expiresAt 세팅)를 원자적으로 처리한다.
     * 품절이면 예매를 FAILED(SOLD_OUT)로 바꾼다. reservationId 기준 멱등.
     * @throws RetryableDeductionException 재시도 가능한 실패
     */
    DeductResult deduct(String reservationId, String ticketItemId, int quantity, Instant expiresAt);
}