package com.ticketing.messaging;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

package com.ticketing.messaging;

import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import org.springframework.stereotype.Component;

@Component
public class InMemoryQueuePublisher implements MessagePublisher {

    private final BlockingQueue<ReservationMessage> queue = new LinkedBlockingQueue<>();

    @Override
    public void publish(ReservationMessage message) {
        queue.offer(message);
    }

    public ReservationMessage take() throws InterruptedException {
        return queue.take();
    }
}