package com.ticketing.reservation.dto;

import com.ticketing.reservation.domain.ReservationStatus;
import jakarta.validation.constraints.NotNull;

public record ReservationPatchRequest(
    @NotNull ReservationStatus status,
    String reason
) {}
