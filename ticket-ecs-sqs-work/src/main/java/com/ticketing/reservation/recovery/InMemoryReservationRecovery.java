package com.ticketing.reservation.recovery;

import com.ticketing.reservation.domain.Reservation;
import com.ticketing.reservation.domain.ReservationStatus;
import com.ticketing.reservation.repository.ReservationRepository;
import com.ticketing.stock.restore.RestoreReason;
import com.ticketing.stock.restore.RestoreResult;
import java.time.Instant;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "ticketing.storage", havingValue = "memory", matchIfMissing = true)
public class InMemoryReservationRecovery implements ReservationRecovery {

    private final ReservationRepository repository;

    public InMemoryReservationRecovery(ReservationRepository repository) {
        this.repository = repository;
    }

    @Override
    public RestoreResult recover(String reservationId, RestoreReason reason) {
        Reservation r = repository.findById(reservationId).orElse(null);
        if (r == null) {
            return RestoreResult.NOTHING_TO_RESTORE;
        }
        ReservationStatus target = reason.targetStatus();
        ReservationStatus status = r.getStatus();

        if (isRestored(status)) {
            return RestoreResult.ALREADY_RESTORED;
        }
        if (status == ReservationStatus.PENDING || status == ReservationStatus.FAILED) {
            return RestoreResult.NOTHING_TO_RESTORE;
        }
        if (status != ReservationStatus.CONFIRMED) {
            return RestoreResult.NOT_RESTORABLE;
        }
        if (reason == RestoreReason.EXPIRED
                && (r.getExpiresAt() == null || r.getExpiresAt().isAfter(Instant.now()))) {
            return RestoreResult.NOT_RESTORABLE;
        }
        boolean changed = repository.transitionStatus(reservationId, ReservationStatus.CONFIRMED,
                target, r.getExpiresAt(), null);
        if (changed) {
            return RestoreResult.RESTORED;
        }
        boolean restored = repository.findById(reservationId)
                .map(latest -> isRestored(latest.getStatus()))
                .orElse(false);
        return restored ? RestoreResult.ALREADY_RESTORED : RestoreResult.NOT_RESTORABLE;
    }

    private static boolean isRestored(ReservationStatus status) {
        return status == ReservationStatus.EXPIRED || status == ReservationStatus.CANCELLED_RESTORED;
    }
}