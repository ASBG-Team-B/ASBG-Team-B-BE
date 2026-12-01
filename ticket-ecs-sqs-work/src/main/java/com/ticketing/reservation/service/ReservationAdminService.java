package com.ticketing.reservation.service;

import com.ticketing.common.exception.BusinessException;
import com.ticketing.common.exception.ErrorCode;
import com.ticketing.reservation.domain.Reservation;
import com.ticketing.reservation.domain.ReservationStatus;
import com.ticketing.reservation.dto.ReservationDetailResponse;
import com.ticketing.reservation.dto.ReservationPatchRequest;
import com.ticketing.reservation.repository.ReservationRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class ReservationAdminService {

    private final ReservationRepository repository;

    public ReservationDetailResponse patchStatus(String reservationId, ReservationPatchRequest req) {
        Reservation r = repository.findById(reservationId)
                .orElseThrow(() -> new BusinessException(ErrorCode.RESERVATION_NOT_FOUND, "해당 예매 내역을 찾을 수 없습니다."));

        ReservationStatus current = r.getStatus();
        ReservationStatus target = req.status();

        if (!current.canPatchTo(target)) {
            String guide = ReservationStatus.guideFor(target);
            throw new BusinessException(ErrorCode.CONFLICT,
                    "수동 상태 변경이 허용되지 않는 전이입니다 (" + current + " -> " + target + "). " + guide);
        }

        String failReason = (req.reason() == null || req.reason().isBlank()) ? "MANUAL_PATCH" : req.reason();
        boolean updated = repository.transitionStatus(reservationId, current, target, r.getExpiresAt(), failReason);
        if (!updated) {
            throw new BusinessException(ErrorCode.CONFLICT, "예매 상태가 변경되어 수동 처리에 실패했습니다.");
        }

        Reservation after = repository.findById(reservationId).orElseThrow();
        return new ReservationDetailResponse(after.getReservationId(), after.getStatus(),
                after.getExpiresAt(), after.getFailReason(), after.getUpdatedAt());
    }
}