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
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.DeleteMessageRequest;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.MessageSystemAttributeName;
import software.amazon.awssdk.services.sqs.model.ReceiveMessageRequest;
import tools.jackson.databind.json.JsonMapper;

/** DLQ 소비자. 큐 URL 이 있고 워커 태스크(ticketing.worker.enabled=true)일 때만 뜬다. DLQ URL 이 없으면 폴링하지 않는다. */
@Component
@ConditionalOnExpression("!'${ticketing.sqs.reservation-queue-url:}'.trim().isEmpty() && ${ticketing.worker.enabled:false}")
public class SqsDeadLetterConsumer {

    private static final Logger log = LoggerFactory.getLogger(SqsDeadLetterConsumer.class);

    private final SqsClient sqsClient;
    private final JsonMapper jsonMapper;
    private final SqsProperties properties;
    private final DlqIngestService dlqIngestService;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "sqs-dead-letter-consumer");
        t.setDaemon(true);
        return t;
    });
    private volatile boolean running = true;

    public SqsDeadLetterConsumer(SqsClient sqsClient, JsonMapper jsonMapper,
                                 SqsProperties properties, DlqIngestService dlqIngestService) {
        this.sqsClient = sqsClient;
        this.jsonMapper = jsonMapper;
        this.properties = properties;
        this.dlqIngestService = dlqIngestService;
    }

    @PostConstruct
    public void start() {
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

        while (running && !Thread.currentThread().isInterrupted()) {
            try {
                for (Message sqsMessage : sqsClient.receiveMessage(request).messages()) {
                    handleMessage(sqsMessage);
                }
            } catch (Exception e) {
                if (!running || Thread.currentThread().isInterrupted()) {
                    break;
                }
                log.warn("SQS DLQ 폴링 실패: cause={}", e.toString());
            }
        }
    }

    void handleMessage(Message sqsMessage) {
        ReservationMessage payload;
        try {
            payload = jsonMapper.readValue(sqsMessage.body(), ReservationMessage.class);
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
