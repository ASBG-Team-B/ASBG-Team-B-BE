package com.ticketing.worker;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import com.ticketing.messaging.EventType;
import com.ticketing.messaging.InMemoryQueuePublisher;
import com.ticketing.messaging.ReservationMessage;
import com.ticketing.stock.RetryableDeductionException;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class ReservationSqsWorkerTest {

    InMemoryQueuePublisher queue = new InMemoryQueuePublisher(3);
    ReservationProcessor processor = mock(ReservationProcessor.class);
    ReservationSqsWorker worker = new ReservationSqsWorker(queue, processor);

    private ReservationMessage message(String id) {
        return new ReservationMessage("RESERVATION_EVENT", 1, id + "#RESERVATION_REQUESTED#1",
                id, "ITEM-1", List.of(), "U1", 2, EventType.RESERVATION_REQUESTED,
                null, Instant.now(), "trace-1");
    }

    @Test
    void 처리에_성공하면_삭제되어_큐와_DLQ가_모두_비어_있다() throws Exception {
        when(processor.process(any())).thenReturn(true);
        queue.publish(message("R1"));

        worker.handle(queue.receive());

        assertEquals(0, queue.size());
        assertEquals(0, queue.deadLetterSize());
    }

    @Test
    void 계속_실패하면_3번_수신_후_DLQ로_이동한다() throws Exception {
        when(processor.process(any())).thenThrow(new RetryableDeductionException("충돌", null));
        queue.publish(message("R2"));

        for (int i = 0; i < 3; i++) {
            worker.handle(queue.receive());
        }

        assertEquals(0, queue.size());
        assertEquals(1, queue.deadLetterSize());
        verify(processor, times(3)).process(any());
    }

    @Test
    void 두번_실패해도_세번째에_성공하면_DLQ로_가지_않는다() throws Exception {
        when(processor.process(any()))
                .thenThrow(new RetryableDeductionException("충돌", null))
                .thenThrow(new RetryableDeductionException("충돌", null))
                .thenReturn(true);
        queue.publish(message("R3"));

        for (int i = 0; i < 3; i++) {
            worker.handle(queue.receive());
        }

        assertEquals(0, queue.size());
        assertEquals(0, queue.deadLetterSize());
    }
}