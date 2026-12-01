package com.ticketing.reservation.repository;

import com.ticketing.reservation.domain.Reservation;
import com.ticketing.reservation.domain.ReservationStatus;
import java.time.Instant;
import java.util.Optional;

public interface ReservationRepository {
    boolean insertIfAbsent(Reservation r);
    Optional<Reservation> findById(String reservationId);
    boolean transitionStatus(String id, ReservationStatus expected, ReservationStatus next,
                             Instant expiresAt, String failReason);

    /** CONFIRMED이고 결제 기한 전일 때만 PAID로 전이합니다. */
    boolean markPaid(String reservationId);
}