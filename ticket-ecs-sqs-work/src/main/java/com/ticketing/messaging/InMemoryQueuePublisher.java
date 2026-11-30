package com.ticketing.messaging;

import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** 로컬용 큐. SQS의 재전달(maxReceiveCount)과 DLQ 이동을 흉내낸다. */
@Component
public class InMemoryQueuePublisher implements MessagePublisher {

    private static final Logger log = LoggerFactory.getLogger(InMemoryQueuePublisher.class);

    private final BlockingQueue<QueueEnvelope> queue = new LinkedBlockingQueue<>();
    private final BlockingQueue<QueueEnvelope> deadLetters = new LinkedBlockingQueue<>();
    private final int maxReceiveCount;

    public InMemoryQueuePublisher(@Value("${reservation.queue.max-receive-count:3}") int maxReceiveCount) {
        this.maxReceiveCount = maxReceiveCount;
    }

    @Override
    public void publish(ReservationMessage message) {
        queue.add(new QueueEnvelope(message));
        log.info("큐 발행: reservationId={}, eventType={}", message.reservationId(), message.eventType());
    }

    /** 메시지가 올 때까지 대기. 수신 횟수가 1 증가한다. */
    public QueueEnvelope receive() throws InterruptedException {
        QueueEnvelope env = queue.take();
        env.increaseReceiveCount();
        return env;
    }

    /** 처리 완료. 이미 큐에서 빠져 있으므로 로그만 남긴다. */
    public void delete(QueueEnvelope env) {
        log.debug("메시지 삭제: reservationId={}", env.message().reservationId());
    }

    /** 삭제하지 않은 메시지(가시성 타임아웃 만료 모사): 재전달하거나, 한도를 넘으면 DLQ로 보낸다. */
    public void release(QueueEnvelope env) {
        if (env.receiveCount() >= maxReceiveCount) {
            deadLetters.add(env);
            log.warn("DLQ 이동: reservationId={}, receiveCount={}",
                    env.message().reservationId(), env.receiveCount());
        } else {
            queue.add(env);
            log.info("재전달 대기: reservationId={}, receiveCount={}",
                    env.message().reservationId(), env.receiveCount());
        }
    }

    public QueueEnvelope takeDeadLetter() throws InterruptedException {
        return deadLetters.take();
    }

    public int size() { return queue.size(); }
    public int deadLetterSize() { return deadLetters.size(); }
}