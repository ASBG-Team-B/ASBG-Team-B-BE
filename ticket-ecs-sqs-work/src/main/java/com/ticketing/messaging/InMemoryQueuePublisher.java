package com.ticketing.messaging;

import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.stereotype.Component;

/** 로컬용 큐. SQS의 재전달(maxReceiveCount)과 DLQ 이동을 흉내낸다. */
@Component
@ConditionalOnExpression("'${ticketing.sqs.reservation-queue-url:}'.trim().isEmpty()")
public class InMemoryQueuePublisher implements MessagePublisher, MessageConsumer, DeadLetterConsumer {

    private static final Logger log = LoggerFactory.getLogger(InMemoryQueuePublisher.class);

    private final BlockingQueue<QueueEnvelope> queue = new LinkedBlockingQueue<>();
    private final BlockingQueue<QueueEnvelope> deadLetters = new LinkedBlockingQueue<>();
    /** DLQ 적재를 끝내 못 한 메시지의 보관함. 운영자가 확인할 때까지 버리지 않는다. */
    private final List<QueueEnvelope> parked = new CopyOnWriteArrayList<>();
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

    /** DLQ 적재에 실패한 봉투를 DLQ 큐로 되돌린다(메시지 유실 방지). */
    public void requeueDeadLetter(QueueEnvelope env) {
        env.increaseRedriveCount();
        deadLetters.add(env);
        log.warn("DLQ 적재 재투입: reservationId={}, redriveCount={}",
                env.message().reservationId(), env.redriveCount());
    }

    /** 재투입 한도를 넘긴 봉투를 보관함에 둔다(운영자 확인 대상). */
    public void park(QueueEnvelope env) {
        parked.add(env);
        log.error("DLQ 적재 보류(수동 확인 필요): reservationId={}, eventType={}, redriveCount={}, traceId={}",
                env.message().reservationId(), env.message().eventType(),
                env.redriveCount(), env.message().traceId());
    }

    public List<QueueEnvelope> parked() { return List.copyOf(parked); }

    public int size() { return queue.size(); }
    public int deadLetterSize() { return deadLetters.size(); }
    public int parkedSize() { return parked.size(); }
}