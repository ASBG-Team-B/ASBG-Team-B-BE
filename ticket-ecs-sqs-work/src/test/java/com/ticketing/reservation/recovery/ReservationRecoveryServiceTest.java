package com.ticketing.reservation.recovery;

import static org.junit.jupiter.api.Assertions.*;

import com.ticketing.common.exception.BusinessException;
import com.ticketing.common.exception.ErrorCode;
import com.ticketing.reservation.domain.Reservation;
import com.ticketing.reservation.domain.ReservationStatus;
import com.ticketing.reservation.repository.InMemoryReservationRepository;
import com.ticketing.stock.restore.RestoreReason;
import com.ticketing.stock.restore.RestoreResult;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class ReservationRecoveryServiceTest {

    InMemoryReservationRepository repository = new InMemoryReservationRepository();

    private void confirmed(String id) {
        repository.insertIfAbsent(new Reservation(id, "U1", "ITEM-1", 1));
        repository.transitionStatus(id, ReservationStatus.PENDING, ReservationStatus.CONFIRMED,
                Instant.now().minusSeconds(1), null);
    }

    @Test
    void 없는_예매는_404() {
        ReservationRecoveryService service = new ReservationRecoveryService(repository, (id, r) -> RestoreResult.RESTORED);

        BusinessException e = assertThrows(BusinessException.class, () -> service.recover("NOPE", RestoreReason.EXPIRED));
        assertEquals(ErrorCode.RESERVATION_NOT_FOUND, e.errorCode());
    }

    @Test
    void RESTORED와_ALREADY_RESTORED는_모두_성공이다() {
        confirmed("R1");
        for (RestoreResult r : new RestoreResult[]{RestoreResult.RESTORED, RestoreResult.ALREADY_RESTORED}) {
            ReservationRecoveryService service = new ReservationRecoveryService(repository, (id, reason) -> r);
            assertEquals(r, service.recover("R1", RestoreReason.EXPIRED).result());
        }
    }

    @Test
    void NOT_RESTORABLE과_NOTHING_TO_RESTORE는_409() {
        confirmed("R2");
        for (RestoreResult r : new RestoreResult[]{RestoreResult.NOT_RESTORABLE, RestoreResult.NOTHING_TO_RESTORE}) {
            ReservationRecoveryService service = new ReservationRecoveryService(repository, (id, reason) -> r);
            BusinessException e = assertThrows(BusinessException.class, () -> service.recover("R2", RestoreReason.EXPIRED));
            assertEquals(ErrorCode.CONFLICT, e.errorCode());
        }
    }
}