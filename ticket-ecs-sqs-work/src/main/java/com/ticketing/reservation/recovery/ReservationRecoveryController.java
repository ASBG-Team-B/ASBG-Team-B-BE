package com.ticketing.reservation.recovery;

import com.ticketing.common.exception.BusinessException;
import com.ticketing.common.exception.ErrorCode;
import com.ticketing.common.response.ApiResponse;
import com.ticketing.common.security.AdminGuard;
import com.ticketing.stock.restore.RestoreReason;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/reservations")
public class ReservationRecoveryController {

    private final ReservationRecoveryService service;

    public ReservationRecoveryController(ReservationRecoveryService service) {
        this.service = service;
    }

    /** 결제 기한 만료 처리 (스케줄러/관리자) */
    @PostMapping("/{id}/expire")
    public ApiResponse<RecoveryResponse> expire(
            @RequestHeader(value = "X-User-Role", required = false) String role,
            @PathVariable String id) {
        AdminGuard.requireAdminOrService(role);
        return ApiResponse.ok(service.recover(id, RestoreReason.EXPIRED));
    }

    /** 실패 건 재고 복구 (reason: PAYMENT_FAILED 또는 WORKER_ERROR) */
    @PostMapping("/{id}/restore")
    public ApiResponse<RecoveryResponse> restore(
            @RequestHeader(value = "X-User-Role", required = false) String role,
            @PathVariable String id,
            @Valid @RequestBody RestoreRequest req) {
        AdminGuard.requireAdminOrService(role);
        if (req.reason() == RestoreReason.EXPIRED) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "만료는 /expire 를 사용하세요.");
        }
        return ApiResponse.ok(service.recover(id, req.reason()));
    }
}