package com.ticketing.stock;

/** 재시도 가능한 차감 실패. 던지면 메시지를 삭제하지 않는다(재전달 → DLQ). */
public class RetryableDeductionException extends RuntimeException {
    public RetryableDeductionException(String message, Throwable cause) {
        super(message, cause);
    }
}