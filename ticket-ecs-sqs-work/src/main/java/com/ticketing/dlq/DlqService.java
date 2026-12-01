package com.ticketing.dlq;

import com.ticketing.common.exception.BusinessException;
import com.ticketing.common.exception.ErrorCode;
import com.ticketing.messaging.MessagePublisher;
import com.ticketing.messaging.ReservationMessage;
import com.ticketing.reservation.domain.Reservation;
import com.ticketing.reservation.domain.ReservationStatus;
import com.ticketing.reservation.dto.ReservationCreateRequest;
import com.ticketing.reservation.repository.ReservationRepository;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class DlqService {

    private final DlqEventRepository dlqRepository;
    private final ReservationRepository reservationRepository;
    private final MessagePublisher publisher;

    public List<DlqEvent> list(DlqStatus status) {
        DlqStatus target = status == null ? DlqStatus.QUARANTINED : status;
        return dlqRepository.findByStatus(target);
    }

    public DlqEvent retry(long dlqId, String handledBy) {
        DlqEvent event = dlqRepository.findById(dlqId)
                .orElseThrow(() -> new BusinessException(ErrorCode.DLQ_ITEM_NOT_FOUND, "DLQ 항목을 찾을 수 없습니다."));

        String errorCode = event.getErrorCode();
        if (!"WORKER_ERROR".equals(errorCode) && !"MAX_RECEIVE_COUNT_EXCEEDED".equals(errorCode)) {
            throw new BusinessException(ErrorCode.CONFLICT, "WORKER_ERROR 또는 MAX_RECEIVE_COUNT_EXCEEDED 건만 재처리할 수 있습니다.");
        }

        if (!dlqRepository.transition(dlqId, DlqStatus.QUARANTINED, DlqStatus.REDRIVING, handledBy)) {
            throw new BusinessException(ErrorCode.CONFLICT, "재처리 가능한 상태(QUARANTINED)가 아닙니다.");
        }

        Reservation reservation = reservationRepository.findById(event.getReservationId()).orElse(null);
        if (reservation == null || reservation.getStatus() != ReservationStatus.FAILED) {
            dlqRepository.transition(dlqId, DlqStatus.REDRIVING, DlqStatus.QUARANTINED, handledBy);
            throw new BusinessException(ErrorCode.CONFLICT, "FAILED 상태 예매만 재처리할 수 있습니다.");
        }

        boolean restored = reservationRepository.transitionStatus(
                event.getReservationId(), ReservationStatus.FAILED, ReservationStatus.PENDING, null, null);
        if (!restored) {
            dlqRepository.transition(dlqId, DlqStatus.REDRIVING, DlqStatus.QUARANTINED, handledBy);
            throw new BusinessException(ErrorCode.CONFLICT, "예매 상태 복원에 실패했습니다.");
        }

        ReservationMessage msg = event.getPayload() != null
                ? event.getPayload()
                : ReservationMessage.requested(
                        event.getReservationId(),
                        reservation.getUserId(),
                        new ReservationCreateRequest(
                                reservation.getTicketItemId(),
                                List.of(),
                                reservation.getQuantity()),
                        null);

        try {
            publisher.publish(msg);
        } catch (Exception e) {
            reservationRepository.transitionStatus(
                    event.getReservationId(), ReservationStatus.PENDING, ReservationStatus.FAILED, null, event.getErrorCode());
            dlqRepository.transition(dlqId, DlqStatus.REDRIVING, DlqStatus.QUARANTINED, handledBy);
            throw new BusinessException(ErrorCode.QUEUE_UNAVAILABLE, "DLQ 재발행에 실패했습니다.");
        }

        // 발행에 성공한 뒤에는 예외가 나도 예매를 되돌리지 않는다.
        dlqRepository.transition(dlqId, DlqStatus.REDRIVING, DlqStatus.REDRIVEN, handledBy);
        return dlqRepository.findById(dlqId).orElseThrow();
    }

    public DlqEvent discard(long dlqId, String handledBy) {
        dlqRepository.findById(dlqId)
                .orElseThrow(() -> new BusinessException(ErrorCode.DLQ_ITEM_NOT_FOUND, "DLQ 항목을 찾을 수 없습니다."));

        if (!dlqRepository.transition(dlqId, DlqStatus.QUARANTINED, DlqStatus.DISCARDED, handledBy)) {
            throw new BusinessException(ErrorCode.CONFLICT, "QUARANTINED 상태만 삭제(폐기)할 수 있습니다.");
        }
        return dlqRepository.findById(dlqId).orElseThrow();
    }
}