package com.ticketing.reservation.repository;

import com.ticketing.reservation.domain.Reservation;
import com.ticketing.reservation.domain.ReservationStatus;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Repository;

/** ticketing.storage=memory(기본)일 때 사용. dynamodb 이면 DynamoReservationRepository 가 대신 쓰입니다. */
@Repository
@ConditionalOnProperty(name = "ticketing.storage", havingValue = "memory", matchIfMissing = true)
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
    public boolean transitionStatus(String id, ReservationStatus expected, ReservationStatus next,
                                    Instant expiresAt, String failReason) {
        boolean[] changed = {false};
        store.computeIfPresent(id, (k, v) -> {
            if (v.getStatus() == expected) {
                v.changeTo(next, expiresAt, failReason);
                changed[0] = true;
            }
            return v;
        });
        return changed[0];
    }
    @Override
    public boolean markPaid(String reservationId) {
        boolean[] changed = {false};
        store.computeIfPresent(reservationId, (k, v) -> {
            if (v.getStatus() == ReservationStatus.CONFIRMED
                    && v.getExpiresAt() != null && v.getExpiresAt().isAfter(Instant.now())) {
                v.changeTo(ReservationStatus.PAID, v.getExpiresAt(), v.getFailReason());
                changed[0] = true;
            }
            return v;
        });
        return changed[0];
    }
}