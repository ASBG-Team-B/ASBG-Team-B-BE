package com.ticketing.messaging;

import io.awspring.cloud.sqs.operations.SqsTemplate;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class SqsPublisher {

    private final SqsTemplate sqsTemplate;

    public void publish(String queueName, ReservationMessage message) {
        sqsTemplate.send(queueName, message);
    }
}
