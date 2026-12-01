package com.ticketing.reservation.recovery;

import com.ticketing.common.exception.BusinessException;
import com.ticketing.common.exception.ErrorCode;
import com.ticketing.reservation.domain.Reservation;
import com.ticketing.reservation.repository.ReservationRepository;
import com.ticketing.stock.RetryableStockException;
import com.ticketing.stock.restore.RestoreReason;
import com.ticketing.stock.restore.RestoreResult;
import org.springframework.stereotype.Service;

@Service
public class ReservationRecoveryService {

    private final ReservationRepository repository;
    private final ReservationRecovery recovery;

    public ReservationRecoveryService(ReservationRepository repository, ReservationRecovery recovery) {
        this.repository = repository;
        this.recovery = recovery;
    }

    public RecoveryResponse recover(String reservationId, RestoreReason reason) {
        repository.findById(reservationId).orElseThrow(() ->
                new BusinessException(ErrorCode.RESERVATION_NOT_FOUND, "해당 예매 내역을 찾을 수 없습니다."));

        RestoreResult result;
        try {
            result = recovery.recover(reservationId, reason);
        } catch (RetryableStockException e) {
            throw new BusinessException(ErrorCode.RESTORE_FAILED, "재고 복구가 지연되고 있습니다. 잠시 후 다시 시도하세요.");
        }

        if (result == RestoreResult.NOT_RESTORABLE) {
            throw new BusinessException(ErrorCode.CONFLICT, "복구할 수 없는 상태입니다. (이미 결제됐거나 결제 기한 전)");
        }
        if (result == RestoreResult.NOTHING_TO_RESTORE) {
            throw new BusinessException(ErrorCode.CONFLICT, "재고가 차감된 적 없는 예매입니다.");
        }

        // RESTORED, ALREADY_RESTORED 는 모두 성공(멱등)
        Reservation r = repository.findById(reservationId).orElseThrow();
        return new RecoveryResponse(reservationId, result, r.getStatus());
    }
}