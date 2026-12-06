package com.ticketing.messaging.sqs;

import com.ticketing.messaging.QueueEnvelope;
import com.ticketing.messaging.ReservationMessage;
import com.ticketing.stock.metrics.StockMetrics;
import com.ticketing.worker.DlqIngestService;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.DeleteMessageRequest;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.MessageSystemAttributeName;
import software.amazon.awssdk.services.sqs.model.ReceiveMessageRequest;
import tools.jackson.databind.json.JsonMapper;

@Component
@ConditionalOnExpression("!'${ticketing.sqs.reservation-queue-url:}'.trim().isEmpty() && ${ticketing.worker.enabled:false}")
public class SqsDeadLetterConsumer {

    private static final Logger log = LoggerFactory.getLogger(SqsDeadLetterConsumer.class);
    private static final long INITIAL_BACKOFF_MILLIS = 1_000L;
    private static final long MAX_BACKOFF_MILLIS = 10_000L;

    private final SqsClient sqsClient;
    private final JsonMapper jsonMapper;
    private final SqsProperties properties;
    private final DlqIngestService dlqIngestService;
    private final boolean dlqConsumerEnabled;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "sqs-dead-letter-consumer");
        t.setDaemon(true);
        return t;
    });
    private volatile boolean running = true;

    public SqsDeadLetterConsumer(
        SqsClient sqsClient,
        JsonMapper jsonMapper,
        SqsProperties properties,
        DlqIngestService dlqIngestService,
        @Value("${ticketing.sqs.dlq-consumer-enabled:false}") boolean dlqConsumerEnabled
    ) {
        this.sqsClient = sqsClient;
        this.jsonMapper = jsonMapper;
        this.properties = properties;
        this.dlqIngestService = dlqIngestService;
        this.dlqConsumerEnabled = dlqConsumerEnabled;
    }

    @PostConstruct
    public void start() {
        if (!dlqConsumerEnabled) {
            log.info("ticketing.sqs.dlq-consumer-enabled=false 로 SQS DLQ 소비자 비활성화");
            return;
        }
        if (!properties.hasReservationDlq()) {
            log.info("TICKETING_SQS_RESERVATION_DLQ_URL 미설정으로 SQS DLQ 소비자 비활성화");
            return;
        }
        executor.submit(this::pollLoop);
    }

    private void pollLoop() {
        ReceiveMessageRequest request = ReceiveMessageRequest.builder()
            .queueUrl(properties.reservationDlqUrl())
            .waitTimeSeconds(properties.waitTimeSeconds())
            .maxNumberOfMessages(properties.maxNumberOfMessages())
            .messageAttributeNames(List.of(SqsMessagePublisher.RUN_ID_ATTRIBUTE))
            .messageSystemAttributeNames(List.of(MessageSystemAttributeName.APPROXIMATE_RECEIVE_COUNT))
            .build();

        long backoffMillis = INITIAL_BACKOFF_MILLIS;
        while (running && !Thread.currentThread().isInterrupted()) {
            try {
                List<Message> messages = sqsClient.receiveMessage(request).messages();
                backoffMillis = INITIAL_BACKOFF_MILLIS;
                for (Message sqsMessage : messages) {
                    handleMessage(sqsMessage);
                }
            } catch (Exception e) {
                if (!running || Thread.currentThread().isInterrupted()) {
                    break;
                }
                log.warn("SQS DLQ 폴링 실패({}ms 후 재시도): cause={}", backoffMillis, e.toString());
                if (!sleepInterruptibly(backoffMillis)) {
                    break;
                }
                backoffMillis = Math.min(backoffMillis * 2, MAX_BACKOFF_MILLIS);
            }
        }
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

    void handleMessage(Message sqsMessage) {
        ReservationMessage payload;
        try {
            payload = jsonMapper.readValue(sqsMessage.body(), ReservationMessage.class);
            if (payload == null) {
                throw new IllegalArgumentException("메시지 본문이 JSON null 입니다");
            }
        } catch (Exception e) {
            log.error("DLQ 포이즌 메시지 역직렬화 실패로 삭제: messageId={}, bodySnippet={}, cause={}",
                sqsMessage.messageId(), SqsMessageConsumer.snippet(sqsMessage.body()), e.toString());
            sqsClient.deleteMessage(DeleteMessageRequest.builder()
                .queueUrl(properties.reservationDlqUrl())
                .receiptHandle(sqsMessage.receiptHandle())
                .build());
            return;
        }

        int receiveCount = SqsMessageConsumer.parseApproximateReceiveCount(sqsMessage);
        String runId = SqsMessageConsumer.resolveRunId(sqsMessage, payload);
        QueueEnvelope env = new QueueEnvelope(payload, sqsMessage.receiptHandle(), receiveCount);

        MDC.put(StockMetrics.RUN_ID_MDC_KEY, runId);
        try {
            dlqIngestService.ingest(env);
            sqsClient.deleteMessage(DeleteMessageRequest.builder()
                .queueUrl(properties.reservationDlqUrl())
                .receiptHandle(sqsMessage.receiptHandle())
                .build());
        } catch (Exception e) {
            log.error("SQS DLQ 적재 실패(삭제 안 함): reservationId={}, messageId={}, receiveCount={}, runId={}, cause={}",
                payload.reservationId(), sqsMessage.messageId(), receiveCount, runId, e.toString());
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