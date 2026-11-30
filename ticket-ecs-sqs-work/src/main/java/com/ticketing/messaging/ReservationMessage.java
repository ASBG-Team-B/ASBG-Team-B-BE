package com.ticketing.messaging;

import com.ticketing.reservation.dto.ReservationCreateRequest;
import java.time.Instant;
import java.util.List;

public record ReservationMessage(
    String messageType,
    int schemaVersion,
    String idempotencyKey,
    String reservationId,
    String ticketItemId,
    List<String> seatIds,
    String userId,
    int quantity,
    EventType eventType,
    Instant expiresAt,
    Instant occurredAt,
    String traceId
) {
    public static ReservationMessage requested(String reservationId, String userId,
            ReservationCreateRequest req, String traceId) {
        return new ReservationMessage("RESERVATION_EVENT", 1,
            reservationId + "#" + EventType.RESERVATION_REQUESTED + "#1",
            reservationId, req.ticketItemId(), req.seatIds(), userId, req.quantity(),
            EventType.RESERVATION_REQUESTED, null, Instant.now(), traceId);
    }
}
