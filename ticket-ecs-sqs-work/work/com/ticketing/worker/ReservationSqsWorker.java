package com.ticketing.worker;

import com.ticketing.messaging.InMemoryQueuePublisher;
import com.ticketing.messaging.ReservationMessage;
import com.ticketing.reservation.domain.ReservationStatus;
import com.ticketing.reservation.repository.ReservationRepository;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@Component
@Profile({"worker", "local"})
public class ReservationSqsWorker {

    private static final Logger log = LoggerFactory.getLogger(ReservationSqsWorker.class);

    private final InMemoryQueuePublisher queuePublisher;
    private final ReservationRepository reservationRepository;
    private final InMemoryQueuePublisher queue;
    private final ReservationProcessor processor;

    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "reservation-sqs-worker");
        t.setDaemon(true);
        return t;
    });

    private volatile boolean running = true;

    public ReservationSqsWorker(
            InMemoryQueuePublisher queuePublisher,
            ReservationRepository reservationRepository
    ) {
        this.queuePublisher = queuePublisher;
        this.reservationRepository = reservationRepository;
    }

    @PostConstruct
    public void start() {
        executor.submit(this::pollLoop);
    }

    private void pollLoop() {
        while (running) {
            try {
                ReservationMessage message = queuePublisher.take();
                process(message);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                log.error("예매 큐 메시지 처리 중 오류 발생", e);
            }
        }
    }

    public void process(ReservationMessage message) {
        String reservationId = message.reservationId();
        switch (message.eventType()) {
            case RESERVATION_REQUESTED -> {
                // 추후 StockService.deductStock(...) 연동 지점
                boolean updated = reservationRepository.transitionStatus(
                        reservationId,
                        ReservationStatus.PENDING,
                        ReservationStatus.CONFIRMED,
                        null
                );
                if (updated) {
                    log.info("예매 확정 완료: reservationId={}, traceId={}",
                            reservationId, message.traceId());
                } else {
                    log.warn("예매 확정 전이 스킵(현재 상태가 PENDING이 아님): reservationId={}",
                            reservationId);
                }
            }
            case EXPIRED, RESTORE_REQUIRED -> log.info(
                    "후속 이벤트 수신: eventType={}, reservationId={}",
                    message.eventType(), reservationId
            );
        }
    }

    @PreDestroy
    public void stop() {
        running = false;
        executor.shutdownNow();
    }

    private void pollLoop() {
        while (running) {
            try {
                ReservationMessage message = queue.take();
                try {
                    processor.process(message);
                } catch (Exception e) {
                    log.error("처리 실패: reservationId={}", message.reservationId(), e);
                    // TODO: 재시도 횟수 증가 후 재투입, 초과 시 DLQ 큐로 이동
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }
}