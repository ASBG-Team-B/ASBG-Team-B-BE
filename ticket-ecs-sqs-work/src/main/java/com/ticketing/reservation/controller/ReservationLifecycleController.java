package com.ticketing.reservation.controller;

import com.ticketing.common.response.ApiResponse;
import com.ticketing.reservation.dto.ReservationDetailResponse;
import com.ticketing.reservation.service.ReservationLifecycleService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/reservations")
@RequiredArgsConstructor
public class ReservationLifecycleController {

    private final ReservationLifecycleService lifecycleService;

    @PostMapping("/{id}/pay")
    public ApiResponse<ReservationDetailResponse> pay(
            @RequestHeader(value = "X-User-Id", required = false, defaultValue = "anonymous") String userId,
            @PathVariable String id) {
        return ApiResponse.ok(lifecycleService.pay(userId, id));
    }

    @DeleteMapping("/{id}")
    public ApiResponse<ReservationDetailResponse> cancel(
            @RequestHeader(value = "X-User-Id", required = false, defaultValue = "anonymous") String userId,
            @PathVariable String id) {
        return ApiResponse.ok(lifecycleService.cancel(userId, id));
    }
}