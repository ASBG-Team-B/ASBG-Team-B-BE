package com.ticketing.worker;

import com.ticketing.messaging.InMemoryQueuePublisher;
import com.ticketing.messaging.ReservationMessage;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@Component
public class ReservationSqsWorker {

    private static final Logger log = LoggerFactory.getLogger(ReservationSqsWorker.class);

    private final InMemoryQueuePublisher queue;
    private final ReservationProcessor processor;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "reservation-sqs-worker");
        t.setDaemon(true);
        return t;
    });
    private volatile boolean running = true;

    public ReservationSqsWorker(InMemoryQueuePublisher queue, ReservationProcessor processor) {
        this.queue = queue;
        this.processor = processor;
    }

    @PostConstruct
    public void start() {
        executor.submit(this::pollLoop);
    }

    private void pollLoop() {
        while (running) {
            try {
                ReservationMessage message = queue.take();
                try {
                    processor.process(message);
                } catch (Exception e) {
                    log.error("처리 실패: reservationId={}", message.reservationId(), e);
                    // TODO: 재시도 후 DLQ 이동
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }

    @PreDestroy
    public void stop() {
        running = false;
        executor.shutdownNow();
    }
}