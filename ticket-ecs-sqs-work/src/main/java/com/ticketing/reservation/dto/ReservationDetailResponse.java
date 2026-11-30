package com.ticketing.reservation.dto;

import com.ticketing.reservation.domain.ReservationStatus;
import java.time.Instant;

public record ReservationDetailResponse(
    String reservationId,
    ReservationStatus status,
    Instant expiresAt,
    String failReason,
    Instant updatedAt
) {}
