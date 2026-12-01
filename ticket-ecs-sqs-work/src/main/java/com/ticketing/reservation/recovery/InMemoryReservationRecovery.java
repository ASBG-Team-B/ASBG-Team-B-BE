package com.ticketing.reservation.recovery;

import com.ticketing.reservation.domain.Reservation;
import com.ticketing.reservation.domain.ReservationStatus;
import com.ticketing.reservation.repository.ReservationRepository;
import com.ticketing.stock.restore.RestoreReason;
import com.ticketing.stock.restore.RestoreResult;
import java.time.Instant;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** 메모리 모드용: 재고 없이 예매 상태만 영아님 복구 규칙과 같게 전이한다. */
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

        if (status == target) {
            return RestoreResult.ALREADY_RESTORED;
        }
        if (status == ReservationStatus.PENDING || status == ReservationStatus.FAILED) {
            return RestoreResult.NOTHING_TO_RESTORE;     // 재고가 차감된 적 없음
        }
        if (status != ReservationStatus.CONFIRMED) {
            return RestoreResult.NOT_RESTORABLE;         // PAID 등
        }
        if (reason == RestoreReason.EXPIRED
                && (r.getExpiresAt() == null || r.getExpiresAt().isAfter(Instant.now()))) {
            return RestoreResult.NOT_RESTORABLE;         // 아직 결제 기한 전
        }
        boolean changed = repository.transitionStatus(reservationId, ReservationStatus.CONFIRMED,
                target, r.getExpiresAt(), null);
        return changed ? RestoreResult.RESTORED : RestoreResult.ALREADY_RESTORED;
    }
}