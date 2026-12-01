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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
- DLQ 큐의 메시지를 dlq_events에 QUARANTINED로 적재하고, 처리 전(PENDING) 예매는 FAILED로 전이한다.
- 적재가 끝날 때까지 메시지를 버리지 않는다: 단기 재시도 → DLQ 큐 재투입 → 한도 초과 시 보관함.
 */
@Component
public class DlqIngestWorker {

    private static final Logger log = LoggerFactory.getLogger(DlqIngestWorker.class);

    static final int MAX_ATTEMPTS = 5;
    static final int MAX_REDRIVES = 3;

    private final InMemoryQueuePublisher queue;
    private final DlqEventRepository dlqRepository;
    private final ReservationRepository reservationRepository;
    private final long backoffMillis;
    private final long redriveDelayMillis;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "dlq-ingest-worker");
        t.setDaemon(true);
        return t;
    });
    private volatile boolean running = true;

    @Autowired
    public DlqIngestWorker(InMemoryQueuePublisher queue, DlqEventRepository dlqRepository,
                           ReservationRepository reservationRepository) {
        this(queue, dlqRepository, reservationRepository, 200, 5_000);
    }

    DlqIngestWorker(InMemoryQueuePublisher queue, DlqEventRepository dlqRepository,
                    ReservationRepository reservationRepository,
                    long backoffMillis, long redriveDelayMillis) {
        this.queue = queue;
        this.dlqRepository = dlqRepository;
        this.reservationRepository = reservationRepository;
        this.backoffMillis = backoffMillis;
        this.redriveDelayMillis = redriveDelayMillis;
    }

    @PostConstruct
    public void start() {
        executor.submit(() -> {
            while (running) {
                try {
                    handle(queue.takeDeadLetter());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        });
    }

    /** 적재에 성공할 때까지 봉투를 쥐고 재시도한다. 끝까지 실패하면 큐로 되돌리거나 보관함에 둔다. */
    void handle(QueueEnvelope env) {
        String reservationId = env.message().reservationId();
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                ingest(env);
                return;
            } catch (Exception e) {
                log.warn("DLQ 적재 실패: reservationId={}, attempt={}, cause={}",
                        reservationId, attempt, e.toString());
                if (attempt < MAX_ATTEMPTS && pause(backoffMillis * attempt)) {
                    continue;
                }
                break;   // 시도 소진 또는 종료 신호
            }
        }
        preserve(env);
    }

    /** 적재하지 못한 봉투를 버리지 않는다. 한도 내에서는 큐로 되돌리고, 넘으면 보관함에 둔다. */
    private void preserve(QueueEnvelope env) {
        if (env.redriveCount() >= MAX_REDRIVES || !running) {
            queue.park(env);
            return;
        }
        if (!pause(redriveDelayMillis) || !running) {
            queue.park(env);
            return;
        }
        queue.requeueDeadLetter(env);
    }

    /** 1) 예매 전이를 먼저, 2) 격리 이벤트는 나중에. 재시도해도 이벤트가 중복되지 않는다. */
    void ingest(QueueEnvelope env) {
        String reservationId = env.message().reservationId();

        // 차감 전(PENDING)인 건만 FAILED. 이미 CONFIRMED 등이면 건드리지 않는다.
        boolean failed = reservationRepository.transitionStatus(reservationId,
                ReservationStatus.PENDING, ReservationStatus.FAILED, null, "WORKER_ERROR");

        DlqEvent event = dlqRepository.create(reservationId, env.message(),
                "MAX_RECEIVE_COUNT_EXCEEDED",
                "수신 " + env.receiveCount() + "회 처리 실패", env.receiveCount());

        log.warn("DLQ 격리: dlqId={}, reservationId={}, reservationFailed={}",
                event.getDlqId(), reservationId, failed);
    }

    private boolean pause(long millis) {
        if (millis <= 0) {
            return true;
        }
        try {
            Thread.sleep(millis);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    @PreDestroy
    public void stop() {
        running = false;
        executor.shutdownNow();
    }
}