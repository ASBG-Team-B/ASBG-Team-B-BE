package com.ticketing.messaging;

public interface MessageConsumer {
    QueueEnvelope receive() throws InterruptedException;
    void delete(QueueEnvelope envelope);
    void release(QueueEnvelope envelope);
}
