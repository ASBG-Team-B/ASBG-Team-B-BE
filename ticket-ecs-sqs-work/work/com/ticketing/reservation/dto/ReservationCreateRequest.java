package com.ticketing.reservation.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import java.util.List;

public record ReservationCreateRequest(
    @NotBlank String ticketItemId,
    List<String> seatIds,
    @Min(1) @Max(10) int quantity
) {}
