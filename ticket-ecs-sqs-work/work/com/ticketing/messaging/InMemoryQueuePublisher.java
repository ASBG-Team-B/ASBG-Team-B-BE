package com.ticketing.messaging;

import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile("local")
public class InMemoryQueuePublisher implements MessagePublisher {

    private static final Logger log = LoggerFactory.getLogger(InMemoryQueuePublisher.class);

    private final BlockingQueue<QueueEnvelope> queue = new LinkedBlockingQueue<>();

    @Override
    public void publish(ReservationMessage message) {
        queue.add(new QueueEnvelope(message, 1));
        log.info("큐 발행: reservationId={}, eventType={}", message.reservationId(), message.eventType());
    }

    /** 워커가 호출. 메시지가 올 때까지 대기 */
    public QueueEnvelope receive() throws InterruptedException {
        return queue.take();
    }

    public void delete(QueueEnvelope envelope) {
        log.debug("큐 메시지 삭제(ACK): reservationId={}", envelope.message().reservationId());
    }

    public void release(QueueEnvelope envelope) {
        QueueEnvelope requeued = new QueueEnvelope(envelope.message(), envelope.receiveCount() + 1);
        queue.offer(requeued);
        log.warn("큐 메시지 재전달 큐에 반환: reservationId={}, nextReceiveCount={}",
                requeued.message().reservationId(), requeued.receiveCount());
    }
}