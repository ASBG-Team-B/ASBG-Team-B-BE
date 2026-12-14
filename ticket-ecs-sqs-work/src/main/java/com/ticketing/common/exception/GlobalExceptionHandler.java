package com.ticketing.common.exception;

import com.ticketing.common.response.ApiResponse;
import com.ticketing.stock.RetryableStockException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(BusinessException.class)
    ResponseEntity<ApiResponse<Void>> biz(BusinessException e) {
        return ResponseEntity.status(e.errorCode().httpStatus())
            .body(ApiResponse.fail(e.errorCode(), e.getMessage()));
    }

    @ExceptionHandler(RetryableStockException.class)
    ResponseEntity<ApiResponse<Void>> retryableStock(RetryableStockException e) {
        log.warn("Retryable stock exception -> 503 [requestId={}]", MDC.get("requestId"), e);
        ErrorCode code = ErrorCode.STOCK_UNAVAILABLE;
        return ResponseEntity.status(code.httpStatus())
            .header(HttpHeaders.RETRY_AFTER, "1")
            .body(ApiResponse.fail(code, "일시적인 재고 처리 충돌이 발생했습니다. 잠시 후 다시 시도해 주세요."));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    ResponseEntity<ApiResponse<Void>> invalid(MethodArgumentNotValidException e) {
        return ResponseEntity.badRequest()
            .body(ApiResponse.fail(ErrorCode.VALIDATION_FAILED, "요청 값이 올바르지 않습니다."));
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<ApiResponse<Void>> etc(Exception e) {
        log.error("Unhandled exception [requestId={}]", MDC.get("requestId"), e);
        return ResponseEntity.status(500)
            .body(ApiResponse.fail(ErrorCode.INTERNAL_ERROR, "서버 내부 오류가 발생했습니다."));
    }
}