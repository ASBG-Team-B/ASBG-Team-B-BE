package com.ticketing.messaging;

import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@Component
public class InMemoryQueuePublisher implements MessagePublisher {

    private static final Logger log = LoggerFactory.getLogger(InMemoryQueuePublisher.class);

    private final BlockingQueue<ReservationMessage> queue = new LinkedBlockingQueue<>();

    @Override
    public void publish(ReservationMessage message) {
        queue.add(message);
        log.info("큐 발행: reservationId={}, eventType={}", message.reservationId(), message.eventType());
    }

    public ReservationMessage take() throws InterruptedException {
        return queue.take();
    }
}
