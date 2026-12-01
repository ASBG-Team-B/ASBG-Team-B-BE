package com.ticketing.reservation;

import static org.junit.jupiter.api.Assertions.*;

import com.ticketing.common.exception.BusinessException;
import com.ticketing.common.exception.ErrorCode;
import com.ticketing.reservation.domain.Reservation;
import com.ticketing.reservation.domain.ReservationStatus;
import com.ticketing.reservation.recovery.InMemoryReservationRecovery;
import com.ticketing.reservation.repository.InMemoryReservationRepository;
import com.ticketing.reservation.service.ReservationLifecycleService;
import com.ticketing.stock.RetryableStockException;
import com.ticketing.stock.restore.RestoreReason;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class ExpiredPaymentStockLeakTest {

    InMemoryReservationRepository repository = new InMemoryReservationRepository();
    InMemoryReservationRecovery real = new InMemoryReservationRecovery(repository);
    List<RestoreReason> calls = new ArrayList<>();
    ReservationLifecycleService service = new ReservationLifecycleService(repository, (id, reason) -> {
        calls.add(reason);
        return real.recover(id, reason);
    });

    private void confirmed(Instant expiresAt) {
        repository.insertIfAbsent(new Reservation("R1", "U1", "ITEM-1", 1));
        repository.transitionStatus("R1", ReservationStatus.PENDING, ReservationStatus.CONFIRMED,
                expiresAt, null);
    }

    private ReservationStatus status() {
        return repository.findById("R1").orElseThrow().getStatus();
    }

    @Test
    void 만료된_예매를_결제하면_복구를_호출한다() {
        confirmed(Instant.now().minusSeconds(1));

        BusinessException e = assertThrows(BusinessException.class, () -> service.pay("U1", "R1"));
        assertEquals(ErrorCode.CONFLICT, e.errorCode());
        assertEquals(List.of(RestoreReason.EXPIRED), calls);
        assertEquals(ReservationStatus.EXPIRED, status());
    }

    @Test
    void 기한이_지난_예매는_markPaid가_거절한다() {
        confirmed(Instant.now().minusSeconds(1));

        assertFalse(repository.markPaid("R1"));
        assertEquals(ReservationStatus.CONFIRMED, status());
    }

    @Test
    void 기한_전_결제는_복구_없이_성공한다() {
        confirmed(Instant.now().plusSeconds(600));

        service.pay("U1", "R1");
        assertEquals(ReservationStatus.PAID, status());
        assertTrue(calls.isEmpty());
    }

    @Test
    void 만료_복구가_지연되면_RESTORE_FAILED() {
        confirmed(Instant.now().minusSeconds(1));
        ReservationLifecycleService failing = new ReservationLifecycleService(repository, (id, reason) -> {
            throw new RetryableStockException("지연", null);
        });

        BusinessException e = assertThrows(BusinessException.class, () -> failing.pay("U1", "R1"));
        assertEquals(ErrorCode.RESTORE_FAILED, e.errorCode());
        assertEquals(ReservationStatus.CONFIRMED, status());
    }
}