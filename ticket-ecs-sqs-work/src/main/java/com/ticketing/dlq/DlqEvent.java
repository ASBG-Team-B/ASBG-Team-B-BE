package com.ticketing.dlq;

import com.ticketing.messaging.ReservationMessage;
import java.time.Instant;
import lombok.Getter;

@Getter
public class DlqEvent {
    private final long dlqId;
    private final String reservationId;
    private final ReservationMessage payload;
    private final String errorCode;
    private final String errorReason;
    private final int retryCount;
    private final Instant createdAt;
    private DlqStatus status;
    private String handledBy;
    private Instant updatedAt;

    public DlqEvent(long dlqId, String reservationId, ReservationMessage payload,
                    String errorCode, String errorReason, int retryCount) {
        this.dlqId = dlqId;
        this.reservationId = reservationId;
        this.payload = payload;
        this.errorCode = errorCode;
        this.errorReason = errorReason;
        this.retryCount = retryCount;
        this.status = DlqStatus.QUARANTINED;
        this.createdAt = Instant.now();
        this.updatedAt = this.createdAt;
    }

    public void changeTo(DlqStatus next, String handledBy) {
        this.status = next;
        this.handledBy = handledBy;
        this.updatedAt = Instant.now();
    }
}