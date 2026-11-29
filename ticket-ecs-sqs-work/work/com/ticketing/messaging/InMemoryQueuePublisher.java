package com.ticketing.messaging;

import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import org.slf4j.Logger;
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

    /** 워커가 호출. 메시지가 올 때까지 대기 */
    public