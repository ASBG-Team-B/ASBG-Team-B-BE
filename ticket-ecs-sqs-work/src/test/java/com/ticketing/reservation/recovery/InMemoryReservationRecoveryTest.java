package com.ticketing.reservation.recovery;

import static org.junit.jupiter.api.Assertions.*;

import com.ticketing.reservation.domain.Reservation;
import com.ticketing.reservation.domain.ReservationStatus;
import com.ticketing.reservation.repository.InMemoryReservationRepository;
import com.ticketing.stock.restore.RestoreReason;
import com.ticketing.stock.restore.RestoreResult;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class InMemoryReservationRecoveryTest {

    InMemoryReservationRepository repository = new InMemoryReservationRepository();
    InMemoryReservationRecovery recovery = new InMemoryReservationRecovery(repository);

    private void confirmed(String id, Instant expiresAt) {
        repository.insertIfAbsent(new Reservation(id, "U1", "ITEM-1", 1));
        repository.transitionStatus(id, ReservationStatus.PENDING, ReservationStatus.CONFIRMED, expiresAt, null);
    }

    @Test
    void 기한이_지난_CONFIRMED는_EXPIRED로_바뀌고_두번째는_멱등() {
        confirmed("R1", Instant.now().minusSeconds(1));

        assertEquals(RestoreResult.RESTORED, recovery.recover("R1", RestoreReason.EXPIRED));
        assertEquals(ReservationStatus.EXPIRED, repository.findById("R1").orElseThrow().getStatus());
        assertEquals(RestoreResult.ALREADY_RESTORED, recovery.recover("R1", RestoreReason.EXPIRED));
    }

    @Test
    void 결제_기한_전에는_만료할_수_없다() {
        confirmed("R2", Instant.now().plusSeconds(600));

        assertEquals(RestoreResult.NOT_RESTORABLE, recovery.recover("R2", RestoreReason.EXPIRED));
        assertEquals(ReservationStatus.CONFIRMED, repository.findById("R2").orElseThrow().getStatus());
    }

    @Test
    void 결제_실패는_CANCELLED_RESTORED로_바뀐다() {
        confirmed("R3", Instant.now().plusSeconds(600));

        assertEquals(RestoreResult.RESTORED, recovery.recover("R3", RestoreReason.PAYMENT_FAILED));
        assertEquals(ReservationStatus.CANCELLED_RESTORED, repository.findById("R3").orElseThrow().getStatus());
    }

    @Test
    void PAID는_복구할_수_없다() {
        confirmed("R4", Instant.now().plusSeconds(600));
        repository.transitionStatus("R4", ReservationStatus.CONFIRMED, ReservationStatus.PAID, null, null);

        assertEquals(RestoreResult.NOT_RESTORABLE, recovery.recover("R4", RestoreReason.PAYMENT_FAILED));
        assertEquals(ReservationStatus.PAID, repository.findById("R4").orElseThrow().getStatus());
    }

    @Test
    void 재고가_차감된_적_없는_PENDING은_복구할_것이_없다() {
        repository.insertIfAbsent(new Reservation("R5", "U1", "ITEM-1", 1));

        assertEquals(RestoreResult.NOTHING_TO_RESTORE, recovery.recover("R5", RestoreReason.WORKER_ERROR));
    }

    @Test
    void 전이_직전에_PAID가_되면_NOT_RESTORABLE() {
        InMemoryReservationRepository racing = new InMemoryReservationRepository() {
            @Override
            public boolean transitionStatus(String id, ReservationStatus expected, ReservationStatus next,
                                            Instant expiresAt, String failReason) {
                if (next == ReservationStatus.CANCELLED_RESTORED) {
                    super.transitionStatus(id, ReservationStatus.CONFIRMED, ReservationStatus.PAID, null, null);
                }
                return super.transitionStatus(id, expected, next, expiresAt, failReason);
            }
        };
        racing.insertIfAbsent(new Reservation("R6", "U1", "ITEM-1", 1));
        racing.transitionStatus("R6", ReservationStatus.PENDING, ReservationStatus.CONFIRMED,
                Instant.now().plusSeconds(600), null);
        assertEquals(RestoreResult.NOT_RESTORABLE,
                new InMemoryReservationRecovery(racing).recover("R6", RestoreReason.PAYMENT_FAILED));
        assertEquals(ReservationStatus.PAID, racing.findById("R6").orElseThrow().getStatus());
    }
}