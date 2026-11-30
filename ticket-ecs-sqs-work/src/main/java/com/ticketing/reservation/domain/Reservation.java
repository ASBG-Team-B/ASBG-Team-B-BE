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
    private String failReason;
    private Instant updatedAt;

    public Reservation(String reservationId, String userId, String ticketItemId, int quantity) {
        this.reservationId = reservationId;
        this.userId = userId;
        this.ticketItemId = ticketItemId;
        this.quantity = quantity;
        this.status = ReservationStatus.PENDING;
        this.updatedAt = Instant.now();
    }

    /** 저장소(DynamoDB)에서 읽어 온 값으로 그대로 복원할 때 사용 */
    public static Reservation of(String reservationId, String userId, String ticketItemId, int quantity,
                                 ReservationStatus status, Instant expiresAt, String failReason,
                                 Instant updatedAt) {
        Reservation r = new Reservation(reservationId, userId, ticketItemId, quantity);
        r.status = status;
        r.expiresAt = expiresAt;
        r.failReason = failReason;
        r.updatedAt = updatedAt;
        return r;
    }

    public void changeTo(ReservationStatus next, Instant expiresAt, String failReason) {
        this.status = next;
        this.expiresAt = expiresAt;
        this.failReason = failReason;
        this.updatedAt = Instant.now();
    }
}