package com.ticketing.worker;

import com.ticketing.dlq.DlqEvent;
import com.ticketing.dlq.DlqEventRepository;
import com.ticketing.messaging.InMemoryQueuePublisher;
import com.ticketing.messaging.QueueEnvelope;
import com.ticketing.reservation.domain.ReservationStatus;
import com.ticketing.reservation.repository.ReservationRepository;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** DLQ 큐의 메시지를 dlq_events에 QUARANTINED로 적재하고, 처리 전(PENDING) 예매는 FAILED로 전이한다. */
@Component
public class DlqIngestWorker {

    private static final Logger log = LoggerFactory.getLogger(DlqIngestWorker.class);

    private final InMemoryQueuePublisher queue;
    private final DlqEventRepository dlqRepository;
    private final ReservationRepository reservationRepository;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "dlq-ingest-worker");
        t.setDaemon(true);
        return t;
    });
    private volatile boolean running = true;

    public DlqIngestWorker(InMemoryQueuePublisher queue, DlqEventRepository dlqRepository,
                           ReservationRepository reservationRepository) {
        this.queue = queue;
        this.dlqRepository = dlqRepository;
        this.reservationRepository = reservationRepository;
    }

    @PostConstruct
    public void start() {
        executor.submit(() -> {
            while (running) {
                try {
                    ingest(queue.takeDeadLetter());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (Exception e) {
                    log.error("DLQ 적재 중 오류", e);
                }
            }
        });
    }

    void ingest(QueueEnvelope env) {
        String reservationId = env.message().reservationId();

        DlqEvent event = dlqRepository.create(reservationId, env.message(),
                "MAX_RECEIVE_COUNT_EXCEEDED",
                "수신 " + env.receiveCount() + "회 처리 실패", env.receiveCount());

        // 차감 전(PENDING)인 건만 FAILED. 이미 CONFIRMED 등이면 건드리지 않는다.
        boolean failed = reservationRepository.transitionStatus(reservationId,
                ReservationStatus.PENDING, ReservationStatus.FAILED, null, "WORKER_ERROR");

        log.warn("DLQ 격리: dlqId={}, reservationId={}, reservationFailed={}",
                event.getDlqId(), reservationId, failed);
    }

    @PreDestroy
    public void stop() {
        running = false;
        executor.shutdownNow();
    }
}