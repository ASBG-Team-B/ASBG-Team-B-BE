package com.ticketing.worker;

import com.ticketing.messaging.MessageConsumer;
import com.ticketing.messaging.QueueEnvelope;
import com.ticketing.messaging.ReservationMessage;
import com.ticketing.stock.RetryableStockException;
import com.ticketing.stock.metrics.StockMetrics;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnExpression("'${ticketing.sqs.reservation-queue-url:}'.trim().isEmpty()")
public class ReservationSqsWorker {

    private static final Logger log = LoggerFactory.getLogger(ReservationSqsWorker.class);
    private static final String DEFAULT_RUN_ID = "none";

    private final MessageConsumer queue;
    private final ReservationProcessor processor;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "reservation-sqs-worker");
        t.setDaemon(true);
        return t;
    });
    private volatile boolean running = true;

    public ReservationSqsWorker(MessageConsumer queue, ReservationProcessor processor) {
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
                handle(queue.receive());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }

    /** 메시지 1건 처리: 정상 완료 시 삭제, 예외 시 삭제하지 않고 재전달/DLQ 판단 */
    void handle(QueueEnvelope env) {
        ReservationMessage msg = env.message();
        String runId = (msg != null && msg.runId() != null && !msg.runId().isBlank())
                ? msg.runId()
                : DEFAULT_RUN_ID;

        MDC.put(StockMetrics.RUN_ID_MDC_KEY, runId);
        try {
            processor.process(msg);
            queue.delete(env);
        } catch (RetryableStockException e) {
            log.warn("재시도 대상 예외로 메시지 릴리즈(삭제 안 함): reservationId={}, receiveCount={}, cause={}",
                    msg.reservationId(), env.receiveCount(), e.toString());
            queue.release(env);
        } catch (Exception e) {
            log.warn("처리 실패(삭제 안 함): reservationId={}, receiveCount={}, cause={}",
                    msg.reservationId(), env.receiveCount(), e.toString());
            queue.release(env);
        } finally {
            MDC.remove(StockMetrics.RUN_ID_MDC_KEY);
        }
    }

    @PreDestroy
    public void stop() {
        running = false;
        executor.shutdownNow();
    }
}
