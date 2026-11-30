package com.ticketing.reservation.service;

import com.ticketing.common.exception.BusinessException;
import com.ticketing.common.exception.ErrorCode;
import com.ticketing.reservation.domain.Reservation;
import com.ticketing.reservation.domain.ReservationStatus;
import com.ticketing.reservation.dto.ReservationDetailResponse;
import com.ticketing.reservation.recovery.ReservationRecovery;
import com.ticketing.reservation.repository.ReservationRepository;
import com.ticketing.stock.RetryableStockException;
import com.ticketing.stock.restore.RestoreReason;
import com.ticketing.stock.restore.RestoreResult;
import java.time.Instant;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class ReservationLifecycleService {

    private final ReservationRepository repository;
    private final ReservationRecovery recovery;

    public ReservationDetailResponse pay(String userId, String reservationId) {
        Reservation r = findOwned(userId, reservationId);
        ReservationStatus current = r.getStatus();

        if (current == ReservationStatus.PAID) {
            return toDetail(r);
        }
        if (current != ReservationStatus.CONFIRMED) {
            throw new BusinessException(ErrorCode.CONFLICT, "결제 가능한 상태가 아닙니다: " + current);
        }
        if (r.getExpiresAt() != null && !r.getExpiresAt().isAfter(Instant.now())) {
            repository.transitionStatus(reservationId, ReservationStatus.CONFIRMED, ReservationStatus.EXPIRED, r.getExpiresAt(), "EXPIRED");
            throw new BusinessException(ErrorCode.CONFLICT, "결제 기한이 만료된 예매입니다.");
        }

        boolean changed = repository.transitionStatus(reservationId, ReservationStatus.CONFIRMED, ReservationStatus.PAID, null, null);
        if (!changed) {
            throw new BusinessException(ErrorCode.CONFLICT, "결제 처리 중 상태가 변경되었습니다.");
        }
        return toDetail(repository.findById(reservationId).orElseThrow());
    }

    public ReservationDetailResponse cancel(String userId, String reservationId) {
        Reservation r = findOwned(userId, reservationId);
        ReservationStatus current = r.getStatus();

        if (current == ReservationStatus.CANCELLED_RESTORED) {
            return toDetail(r);
        }
        if (current == ReservationStatus.PENDING) {
            boolean changed = repository.transitionStatus(reservationId, ReservationStatus.PENDING,
                    ReservationStatus.FAILED, null, "CANCELLED_BY_USER");
            if (!changed) {
                throw new BusinessException(ErrorCode.CONFLICT, "취소 처리 중 상태가 변경되었습니다.");
            }
            return toDetail(repository.findById(reservationId).orElseThrow());
        }
        if (current == ReservationStatus.CONFIRMED) {
            RestoreResult result;
            try {
                result = recovery.recover(reservationId, RestoreReason.PAYMENT_FAILED);
            } catch (RetryableStockException e) {
                throw new BusinessException(ErrorCode.RESTORE_FAILED, "재고 복구 지연으로 취소에 실패했습니다.");
            }
            if (result != RestoreResult.RESTORED && result != RestoreResult.ALREADY_RESTORED) {
                throw new BusinessException(ErrorCode.CONFLICT, "취소할 수 없는 상태입니다.");
            }
            return toDetail(repository.findById(reservationId).orElseThrow());
        }

        throw new BusinessException(ErrorCode.CONFLICT, "현재 상태(" + current + ")에서는 취소할 수 없습니다.");
    }

    private Reservation findOwned(String userId, String reservationId) {
        return repository.findById(reservationId)
                .filter(x -> x.getUserId().equals(userId))
                .orElseThrow(() -> new BusinessException(ErrorCode.RESERVATION_NOT_FOUND, "해당 예매 내역을 찾을 수 없습니다."));
    }

    private ReservationDetailResponse toDetail(Reservation r) {
        return new ReservationDetailResponse(r.getReservationId(), r.getStatus(),
                r.getExpiresAt(), r.getFailReason(), r.getUpdatedAt());
    }
}