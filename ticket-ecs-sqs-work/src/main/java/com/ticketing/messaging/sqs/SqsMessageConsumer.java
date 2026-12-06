package com.ticketing.messaging.sqs;

import com.ticketing.messaging.QueueEnvelope;
import com.ticketing.messaging.ReservationMessage;
import com.ticketing.stock.metrics.StockMetrics;
import com.ticketing.worker.ReservationProcessor;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.DeleteMessageRequest;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.MessageAttributeValue;
import software.amazon.awssdk.services.sqs.model.MessageSystemAttributeName;
import software.amazon.awssdk.services.sqs.model.ReceiveMessageRequest;
import tools.jackson.databind.json.JsonMapper;

/** 메인 큐 소비자. 큐 URL 이 있고 워커 태스크(ticketing.worker.enabled=true)일 때만 뜬다. */
@Component
@ConditionalOnExpression("!'${ticketing.sqs.reservation-queue-url:}'.trim().isEmpty() && ${ticketing.worker.enabled:false}")
public class SqsMessageConsumer {

    private static final Logger log = LoggerFactory.getLogger(SqsMessageConsumer.class);
    private static final long INITIAL_BACKOFF_MILLIS = 1_000L;
    private static final long MAX_BACKOFF_MILLIS = 10_000L;
    private static final String DEFAULT_RUN_ID = "none";

    private final SqsClient sqsClient;
    private final JsonMapper jsonMapper;
    private final SqsProperties properties;
    private final ReservationProcessor processor;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "sqs-message-consumer");
        t.setDaemon(true);
        return t;
    });
    private volatile boolean running = true;

    public SqsMessageConsumer(SqsClient sqsClient, JsonMapper jsonMapper,
                              SqsProperties properties, ReservationProcessor processor) {
        this.sqsClient = sqsClient;
        this.jsonMapper = jsonMapper;
        this.properties = properties;
        this.processor = processor;
    }

    @PostConstruct
    public void start() {
        executor.submit(this::pollLoop);
    }

    private void pollLoop() {
        ReceiveMessageRequest request = ReceiveMessageRequest.builder()
            .queueUrl(properties.reservationQueueUrl())
            .waitTimeSeconds(properties.waitTimeSeconds())
            .maxNumberOfMessages(properties.maxNumberOfMessages())
            .messageAttributeNames(List.of(SqsMessagePublisher.RUN_ID_ATTRIBUTE))
            .messageSystemAttributeNames(List.of(MessageSystemAttributeName.APPROXIMATE_RECEIVE_COUNT))
            .build();

        long backoffMillis = INITIAL_BACKOFF_MILLIS;
        while (running && !Thread.currentThread().isInterrupted()) {
            try {
                for (Message sqsMessage : sqsClient.receiveMessage(request).messages()) {
                    handleMessage(sqsMessage);
                }
                backoffMillis = INITIAL_BACKOFF_MILLIS;
            } catch (Exception e) {
                if (!running || Thread.currentThread().isInterrupted()) {
                    break;
                }
                log.warn("SQS 메인 큐 폴링 실패({}ms 후 재시도): cause={}", backoffMillis, e.toString());
                if (!sleepInterruptibly(backoffMillis)) {
                    break;
                }
                backoffMillis = Math.min(backoffMillis * 2, MAX_BACKOFF_MILLIS);
            }
        }
    }

    void handleMessage(Message sqsMessage) {
        ReservationMessage payload;
        try {
            payload = jsonMapper.readValue(sqsMessage.body(), ReservationMessage.class);
        } catch (Exception e) {
            log.error("SQS 메시지 역직렬화 실패(삭제 안 함): messageId={}, bodySnippet={}, cause={}",
                sqsMessage.messageId(), snippet(sqsMessage.body()), e.toString());
            return;
        }

        int receiveCount = parseApproximateReceiveCount(sqsMessage);
        String runId = resolveRunId(sqsMessage, payload);
        QueueEnvelope env = new QueueEnvelope(payload, sqsMessage.receiptHandle(), receiveCount);

        MDC.put(StockMetrics.RUN_ID_MDC_KEY, runId);
        try {
            // 의도적으로 processor.process(...)를 직접 호출(인메모리 워커의 queue.release 대신 SQS 가시성 타임아웃/DLQ 위임)
            processor.process(env.message());
            sqsClient.deleteMessage(DeleteMessageRequest.builder()
                .queueUrl(properties.reservationQueueUrl())
                .receiptHandle(sqsMessage.receiptHandle())
                .build());
        } catch (Exception e) {
            log.warn("SQS 메시지 처리 실패(삭제 안 함): reservationId={}, messageId={}, receiveCount={}, runId={}, cause={}",
                payload.reservationId(), sqsMessage.messageId(), receiveCount, runId, e.toString());
        } finally {
            MDC.remove(StockMetrics.RUN_ID_MDC_KEY);
        }
    }

    static int parseApproximateReceiveCount(Message sqsMessage) {
        String raw = sqsMessage.attributes().get(MessageSystemAttributeName.APPROXIMATE_RECEIVE_COUNT);
        if (raw == null || raw.isBlank()) {
            return 1;
        }
        try {
            return Integer.parseInt(raw);
        } catch (NumberFormatException ignored) {
            return 1;
        }
    }

    static String resolveRunId(Message sqsMessage, ReservationMessage payload) {
        MessageAttributeValue attr = sqsMessage.messageAttributes().get(SqsMessagePublisher.RUN_ID_ATTRIBUTE);
        if (attr != null && attr.stringValue() != null && !attr.stringValue().isBlank()) {
            return attr.stringValue();
        }
        if (payload != null && payload.runId() != null && !payload.runId().isBlank()) {
            return payload.runId();
        }
        return DEFAULT_RUN_ID;
    }

    static String snippet(String body) {
        if (body == null) return "null";
        return body.length() <= 200 ? body : body.substring(0, 200) + "...";
    }

    @PreDestroy
    public void stop() {
        running = false;
        executor.shutdownNow();
    }

    private boolean sleepInterruptibly(long millis) {
        try {
            Thread.sleep(millis);
            return running && !Thread.currentThread().isInterrupted();
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}