package com.ticketing.common.exception;

public enum ErrorCode {
    VALIDATION_FAILED(400),
    UNAUTHORIZED(401),
    FORBIDDEN(403),
    RESERVATION_NOT_FOUND(404),
    DLQ_ITEM_NOT_FOUND(404),
    STOCK_NOT_FOUND(404),
    CONFLICT(409),
    INTERNAL_ERROR(500),
    RESTORE_FAILED(502),
    QUEUE_UNAVAILABLE(503),
    STOCK_UNAVAILABLE(503);

    private final int httpStatus;

    ErrorCode(int httpStatus) {
        this.httpStatus = httpStatus;
    }

    public int httpStatus() {
        return httpStatus;
    }
}