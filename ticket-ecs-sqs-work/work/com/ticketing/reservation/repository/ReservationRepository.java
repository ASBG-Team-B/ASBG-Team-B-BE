package com.ticketing.reservation.repository;

import com.ticketing.reservation.domain.Reservation;
import com.ticketing.reservation.domain.ReservationStatus;
import java.time.Instant;
import java.util.Optional;

public interface ReservationRepository {
    boolean insertIfAbsent(Reservation r);
    Optional<Reservation> findById(String reservationId);
// ReservationRepository
boolean transitionStatus(String id, ReservationStatus expected,
                         ReservationStatus next, Instant expiresAt, String failReason);
}