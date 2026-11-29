package com.ticketing.common.response;

import com.ticketing.common.exception.ErrorCode;
import org.slf4j.MDC;
import java.util.List;

public record ApiResponse<T>(boolean success, T data, ApiError error, String requestId) {
    public static <T> ApiResponse<T> ok(T data) {
        return new ApiResponse<>(true, data, null, MDC.get("requestId"));
    }

    public static ApiResponse<Void> fail(ErrorCode code, String message) {
        return new ApiResponse<>(false, null,
            new ApiError(code.name(), message, List.of()), MDC.get("requestId"));
    }

    public record ApiError(String code, String message, List<String> details) {}
}
