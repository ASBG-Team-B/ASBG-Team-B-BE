package com.ticketing.messaging.sqs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.ticketing.messaging.EventType;
import com.ticketing.messaging.QueueEnvelope;
import com.ticketing.messaging.ReservationMessage;
import com.ticketing.worker.DlqIngestService;
import com.ticketing.worker.ReservationProcessor;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.DeleteMessageRequest;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.MessageAttributeValue;
import software.amazon.awssdk.services.sqs.model.MessageSystemAttributeName;
import software.amazon.awssdk.services.sqs.model.SendMessageRequest;
import tools.jackson.databind.json.JsonMapper;

class SqsMessagingTest {

    private static final String QUEUE_URL = "https://sqs.ap-northeast-2.amazonaws.com/123456789012/reservation-queue";
    private static final String DLQ_URL = "https://sqs.ap-northeast-2.amazonaws.com/123456789012/reservation-dlq";

    private final JsonMapper jsonMapper = JsonMapper.builder().build();
    private final SqsProperties properties = new SqsProperties(QUEUE_URL, DLQ_URL, 20, 1);

    private ReservationMessage sampleMessage(String runId) {
        return new ReservationMessage(
            "RESERVATION_EVENT", 1, "res-1#RESERVATION_REQUESTED#1",
            "res-1", "item-1", List.of("A1"), "user-1", 1,
            EventType.RESERVATION_REQUESTED, null, Instant.parse("2026-12-06T08:00:00Z"),
            "trace-1", runId
        );
    }

    @Test
    void publishIncludesRunIdMessageAttributeAndDefaultsToNone() {
        SqsClient sqsClient = mock(SqsClient.class);
        SqsMessagePublisher publisher = new SqsMessagePublisher(sqsClient, jsonMapper, properties);

        publisher.publish(sampleMessage("run-42"));
        publisher.publish(sampleMessage(null));

        ArgumentCaptor<SendMessageRequest> captor = ArgumentCaptor.forClass(SendMessageRequest.class);
        verify(sqsClient, times(2)).sendMessage(captor.capture());

        SendMessageRequest first = captor.getAllValues().get(0);
        assertEquals(QUEUE_URL, first.queueUrl());
        assertEquals("run-42", first.messageAttributes().get("run_id").stringValue());
        assertTrue(first.messageBody().contains("\"runId\":\"run-42\""));

        SendMessageRequest second = captor.getAllValues().get(1);
        assertEquals("none", second.messageAttributes().get("run_id").stringValue());
    }

    @Test
    void consumerConvertsToEnvelopeCallsProcessorAndDeletesOnSuccess() {
        SqsClient sqsClient = mock(SqsClient.class);
        ReservationProcessor processor = mock(ReservationProcessor.class);
        when(processor.process(any())).thenReturn(true);

        SqsMessageConsumer consumer = new SqsMessageConsumer(sqsClient, jsonMapper, properties, processor);
        String json = jsonMapper.writeValueAsString(sampleMessage("run-99"));

        Message sqsMsg = Message.builder()
            .messageId("m-1")
            .receiptHandle("rh-1")
            .body(json)
            .attributes(Map.of(MessageSystemAttributeName.APPROXIMATE_RECEIVE_COUNT, "3"))
            .messageAttributes(Map.of("run_id", MessageAttributeValue.builder()
                .dataType("String").stringValue("run-99").build()))
            .build();

        consumer.handleMessage(sqsMsg);

        verify(processor).process(any(ReservationMessage.class));
        verify(sqsClient).deleteMessage(DeleteMessageRequest.builder()
            .queueUrl(QUEUE_URL)
            .receiptHandle("rh-1")
            .build());
    }

    @Test
    void consumerKeepsMessageWhenProcessingFails() {
        SqsClient sqsClient = mock(SqsClient.class);
        ReservationProcessor processor = mock(ReservationProcessor.class);
        when(processor.process(any())).thenThrow(new IllegalStateException("boom"));

        SqsMessageConsumer consumer = new SqsMessageConsumer(sqsClient, jsonMapper, properties, processor);
        Message sqsMsg = Message.builder()
            .messageId("m-2")
            .receiptHandle("rh-2")
            .body(jsonMapper.writeValueAsString(sampleMessage(null)))
            .build();

        consumer.handleMessage(sqsMsg);

        verify(sqsClient, never()).deleteMessage(any(DeleteMessageRequest.class));
    }

    @Test
    void dlqConsumerDeletesPoisonMessageAndIngestsValidMessageWithReceiveCount() {
        SqsClient sqsClient = mock(SqsClient.class);
        DlqIngestService ingestService = mock(DlqIngestService.class);
        SqsDeadLetterConsumer dlqConsumer = new SqsDeadLetterConsumer(sqsClient, jsonMapper, properties, ingestService, true);

        Message poison = Message.builder()
            .messageId("poison-1")
            .receiptHandle("rh-poison")
            .body("{not-json")
            .build();
        dlqConsumer.handleMessage(poison);
        verify(sqsClient).deleteMessage(DeleteMessageRequest.builder()
            .queueUrl(DLQ_URL)
            .receiptHandle("rh-poison")
            .build());
        verify(ingestService, never()).ingest(any());

        Message valid = Message.builder()
            .messageId("dlq-1")
            .receiptHandle("rh-dlq")
            .body(jsonMapper.writeValueAsString(sampleMessage("run-7")))
            .attributes(Map.of(MessageSystemAttributeName.APPROXIMATE_RECEIVE_COUNT, "4"))
            .build();
        dlqConsumer.handleMessage(valid);

        ArgumentCaptor<QueueEnvelope> envCaptor = ArgumentCaptor.forClass(QueueEnvelope.class);
        verify(ingestService).ingest(envCaptor.capture());
        assertEquals(4, envCaptor.getValue().receiveCount());
        assertEquals("rh-dlq", envCaptor.getValue().receiptHandle());
        verify(sqsClient).deleteMessage(DeleteMessageRequest.builder()
            .queueUrl(DLQ_URL)
            .receiptHandle("rh-dlq")
            .build());
    }

    @Test
    void reservationMessageJsonRoundTripHandlesMissingRunId() {
        String legacyJson = """
            {
              "messageType": "RESERVATION_EVENT",
              "schemaVersion": 1,
              "idempotencyKey": "res-2#RESERVATION_REQUESTED#1",
              "reservationId": "res-2",
              "ticketItemId": "item-1",
              "seatIds": ["B1"],
              "userId": "user-2",
              "quantity": 1,
              "eventType": "RESERVATION_REQUESTED",
              "expiresAt": null,
              "occurredAt": "2026-12-06T08:00:00Z",
              "traceId": "trace-2"
            }
            """;
        ReservationMessage deserialized = jsonMapper.readValue(legacyJson, ReservationMessage.class);
        assertEquals("res-2", deserialized.reservationId());
        assertNull(deserialized.runId());
    }
}
