package com.ticketing.reservation.controller;

import com.ticketing.common.response.ApiResponse;
import com.ticketing.common.security.AdminGuard;
import com.ticketing.reservation.dto.ReservationDetailResponse;
import com.ticketing.reservation.dto.ReservationPatchRequest;
import com.ticketing.reservation.service.ReservationAdminService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/reservations")
@RequiredArgsConstructor
public class ReservationAdminController {

    private final ReservationAdminService adminService;

    @PatchMapping("/{id}")
    public ApiResponse<ReservationDetailResponse> patchStatus(
            @RequestHeader(value = "X-User-Role", required = false) String role,
            @PathVariable String id,
            @Valid @RequestBody ReservationPatchRequest req) {
        AdminGuard.requireAdmin(role);
        return ApiResponse.ok(adminService.patchStatus(id, req));
    }
}