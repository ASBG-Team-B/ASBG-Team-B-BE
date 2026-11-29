package com.ticketing.reservation.domain;

import java.time.Instant;
import lombok.Getter;

@Getter
public class Reservation {
    private final String reservationId;
    private final String userId;
    private final String ticketItemId;
    private final int quantity;
    private ReservationStatus status;
    private Instant expiresAt;
    private Instant updatedAt;
    private String failReason;

    public Reservation(String reservationId, String userId, String ticketItemId, int quantity) {
        this.reservationId = reservationId;
        this.userId = userId;
        this.ticketItemId = ticketItemId;
        this.quantity = quantity;
        this.status = ReservationStatus.PENDING;
        this.updatedAt = Instant.now();
    }

    public void transition(ReservationStatus next, Instant expiresAt, String failReason) {
        this.status = next;
        this.expiresAt = expiresAt;
        this.failReason = failReason;
        this.updatedAt = Instant.now();
    }
}
