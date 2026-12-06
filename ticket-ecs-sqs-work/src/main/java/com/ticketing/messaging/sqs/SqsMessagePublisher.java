package com.ticketing.messaging.sqs;

import com.ticketing.messaging.MessagePublisher;
import com.ticketing.messaging.ReservationMessage;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.MessageAttributeValue;
import software.amazon.awssdk.services.sqs.model.SendMessageRequest;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

@Component
@ConditionalOnExpression("!'${ticketing.sqs.reservation-queue-url:}'.trim().isEmpty()")
public class SqsMessagePublisher implements MessagePublisher {

    private static final Logger log = LoggerFactory.getLogger(SqsMessagePublisher.class);
    public static final String RUN_ID_ATTRIBUTE = "run_id";
    private static final String DEFAULT_RUN_ID = "none";

    private final SqsClient sqsClient;
    private final JsonMapper jsonMapper;
    private final SqsProperties properties;

    public SqsMessagePublisher(SqsClient sqsClient, JsonMapper jsonMapper, SqsProperties properties) {
        this.sqsClient = sqsClient;
        this.jsonMapper = jsonMapper;
        this.properties = properties;
    }

    @Override
    public void publish(ReservationMessage message) {
        String runId = (message.runId() != null && !message.runId().isBlank())
            ? message.runId()
            : DEFAULT_RUN_ID;
        try {
            String body = jsonMapper.writeValueAsString(message);
            sqsClient.sendMessage(SendMessageRequest.builder()
                .queueUrl(properties.reservationQueueUrl())
                .messageBody(body)
                .messageAttributes(Map.of(
                    RUN_ID_ATTRIBUTE,
                    MessageAttributeValue.builder()
                        .dataType("String")
                        .stringValue(runId)
                        .build()
                ))
                .build());
            log.info("SQS 발행 완료: reservationId={}, eventType={}, runId={}",
                message.reservationId(), message.eventType(), runId);
        } catch (JacksonException e) {
            throw new IllegalStateException("ReservationMessage 직렬화 실패: reservationId=" + message.reservationId(), e);
        }
    }
}
