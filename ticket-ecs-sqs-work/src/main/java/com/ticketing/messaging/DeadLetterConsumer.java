package com.ticketing.messaging;

public interface DeadLetterConsumer {
    QueueEnvelope takeDeadLetter() throws InterruptedException;
    void requeueDeadLetter(QueueEnvelope envelope);
    void park(QueueEnvelope envelope);
}
