package com.ticketing.worker;

import com.ticketing.dlq.DlqEvent;
import com.ticketing.dlq.DlqEventRepository;
import com.ticketing.messaging.QueueEnvelope;
import com.ticketing.reservation.domain.ReservationStatus;
import com.ticketing.reservation.repository.ReservationRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/** DLQ 메시지 1건을 dlq_events 에 격리하고, 처리 중(PENDING) 예약을 FAILED 로 전이한다. (인메모리·SQS 공용) */
@Service
public class DlqIngestService {

    private static final Logger log = LoggerFactory.getLogger(DlqIngestService.class);

    private final DlqEventRepository dlqRepository;
    private final ReservationRepository reservationRepository;

    public DlqIngestService(DlqEventRepository dlqRepository,
                            ReservationRepository reservationRepository) {
        this.dlqRepository = dlqRepository;
        this.reservationRepository = reservationRepository;
    }

    /** 1) 예약 전이 먼저, 2) 격리 이벤트는 재전달 시 중복 생성되지 않도록 기존 건을 우선 확인한다. */
    public DlqEvent ingest(QueueEnvelope env) {
        String reservationId = env.message().reservationId();

        boolean failed = reservationRepository.transitionStatus(
                reservationId,
                ReservationStatus.PENDING,
                ReservationStatus.FAILED,
                null,
                "WORKER_ERROR");

        DlqEvent event = dlqRepository.findExistingEvent(reservationId, env.message())
                .orElseGet(() -> dlqRepository.create(
                        reservationId,
                        env.message(),
                        "MAX_RECEIVE_COUNT_EXCEEDED",
                        "수신 " + env.receiveCount() + "회 처리 실패",
                        env.receiveCount()));

        log.warn("DLQ 격리: dlqId={}, reservationId={}, reservationFailed={}, receiveCount={}",
                event.getDlqId(), reservationId, failed, env.receiveCount());
        return event;
    }
}