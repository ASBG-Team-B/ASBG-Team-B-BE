package com.ticketing.reservation.repository;

import com.ticketing.reservation.domain.Reservation;
import com.ticketing.reservation.domain.ReservationStatus;
import org.springframework.stereotype.Repository;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

@Repository
public class InMemoryReservationRepository implements ReservationRepository {
    private final ConcurrentHashMap<String, Reservation> store = new ConcurrentHashMap<>();

    @Override
    public boolean insertIfAbsent(Reservation r) {
        return store.putIfAbsent(r.getReservationId(), r) == null;
    }

    @Override
    public Optional<Reservation> findById(String reservationId) {
        return Optional.ofNullable(store.get(reservationId));
    }

    @Override
    public boolean transition(String id, ReservationStatus expected,
                             ReservationStatus next, Instant expiresAt, String failReason) {
        Reservation r = store.computeIfPresent(id, (k, v) -> {
            if (v.getStatus() == expected) {
                v.transition(next, expiresAt, failReason);
                return v;
            }
            return v;
        });
        return r != null && r.getStatus() == next;
    }
}
