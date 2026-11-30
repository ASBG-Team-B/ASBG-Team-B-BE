package com.ticketing.reservation.controller;

import com.ticketing.common.response.ApiResponse;
import com.ticketing.reservation.dto.ReservationAcceptResponse;
import com.ticketing.reservation.dto.ReservationCreateRequest;
import com.ticketing.reservation.dto.ReservationDetailResponse;
import com.ticketing.reservation.service.ReservationService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/queue/reservations")
@RequiredArgsConstructor
public class ReservationQueueController {
    private final ReservationService service;

    @PostMapping
    public ResponseEntity<ApiResponse<ReservationAcceptResponse>> accept(
            @RequestHeader("X-User-Id") String userId,
            @Valid @RequestBody ReservationCreateRequest req) {
        return ResponseEntity.accepted().body(ApiResponse.ok(service.accept(userId, req)));
    }

    @GetMapping("/{id}")
    public ApiResponse<ReservationDetailResponse> get(
            @RequestHeader("X-User-Id") String userId, @PathVariable String id) {
        return ApiResponse.ok(service.get(userId, id));
    }
}
