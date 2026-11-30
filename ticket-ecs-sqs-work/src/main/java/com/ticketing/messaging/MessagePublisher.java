package com.ticketing.messaging;

public interface MessagePublisher {
    void publish(ReservationMessage message);
}
