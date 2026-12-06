package com.ticketing.dlq;

import com.ticketing.messaging.ReservationMessage;
import java.util.List;
import java.util.Optional;

public interface DlqEventRepository {
    DlqEvent create(String reservationId, ReservationMessage payload,
                    String errorCode, String errorReason, int retryCount);
    Optional<DlqEvent> findById(long dlqId);
    default Optional<DlqEvent> findExistingEvent(String reservationId, ReservationMessage payload) {
        return Optional.empty();
    }
    List<DlqEvent> findByStatus(DlqStatus status);
    /** 조건부 전이: 현재 상태가 expected일 때만 변경 (REDRIVING 선점 등에 사용) */
    boolean transition(long dlqId, DlqStatus expected, DlqStatus next, String handledBy);
}