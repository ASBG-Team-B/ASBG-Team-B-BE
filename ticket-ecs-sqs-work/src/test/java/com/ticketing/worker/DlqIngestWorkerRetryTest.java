package com.ticketing.worker;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import com.ticketing.dlq.DlqStatus;
import com.ticketing.dlq.InMemoryDlqEventRepository;
import com.ticketing.messaging.EventType;
import com.ticketing.messaging.InMemoryQueuePublisher;
import com.ticketing.messaging.QueueEnvelope;
import com.ticketing.messaging.ReservationMessage;
import com.ticketing.reservation.repository.ReservationRepository;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class DlqIngestWorkerRetryTest {

    InMemoryQueuePublisher queue = new InMemoryQueuePublisher(3);
    InMemoryDlqEventRepository dlqRepository = new InMemoryDlqEventRepository();
    ReservationRepository reservationRepository = mock(ReservationRepository.class);
    DlqIngestWorker worker = new DlqIngestWorker(queue, dlqRepository, reservationRepository, 0, 0);

    private QueueEnvelope envelope(String id) throws Exception {
        queue.publish(new ReservationMessage("RESERVATION_EVENT", 1, id + "#RESERVATION_REQUESTED#1",
                id, "ITEM-1", List.of(), "U1", 2, EventType.RESERVATION_REQUESTED,
                null, Instant.now(), "trace-1"));
        return queue.receive();
    }

    @Test
    void 일시_실패해도_재시도해서_DLQ_이벤트를_한번만_만든다() throws Exception {
        when(reservationRepository.transitionStatus(any(), any(), any(), any(), any()))
                .thenThrow(new RuntimeException("dynamo throttled"))
                .thenReturn(true);

        worker.handle(envelope("R1"));

        assertEquals(1, dlqRepository.findByStatus(DlqStatus.QUARANTINED).size());
        assertEquals(0, queue.deadLetterSize());
        verify(reservationRepository, times(2)).transitionStatus(any(), any(), any(), any(), any());
    }

    @Test
    void 단기_재시도가_모두_실패하면_메시지를_버리지_않고_DLQ_큐로_되돌린다() throws Exception {
        when(reservationRepository.transitionStatus(any(), any(), any(), any(), any()))
                .thenThrow(new RuntimeException("dynamo down"));

        worker.handle(envelope("R2"));

        assertEquals(0, dlqRepository.findByStatus(DlqStatus.QUARANTINED).size());
        assertEquals(1, queue.deadLetterSize());     // 유실되지 않고 큐에 남음
        assertEquals(0, queue.parkedSize());
        verify(reservationRepository, times(DlqIngestWorker.MAX_ATTEMPTS))
                .transitionStatus(any(), any(), any(), any(), any());
    }

    @Test
    void 되돌려진_메시지는_복구되면_이벤트가_한번만_만들어진다() throws Exception {
        when(reservationRepository.transitionStatus(any(), any(), any(), any(), any()))
                .thenThrow(new RuntimeException("dynamo down"))
                .thenThrow(new RuntimeException("dynamo down"))
                .thenThrow(new RuntimeException("dynamo down"))
                .thenThrow(new RuntimeException("dynamo down"))
                .thenThrow(new RuntimeException("dynamo down"))
                .thenReturn(true);                    // 재투입 후 첫 시도에서 복구
        QueueEnvelope env = envelope("R3");

        worker.handle(env);
        worker.handle(queue.takeDeadLetter());

        assertEquals(1, dlqRepository.findByStatus(DlqStatus.QUARANTINED).size());
        assertEquals(0, queue.deadLetterSize());
        assertEquals(0, queue.parkedSize());
    }

    @Test
    void 재투입_한도를_넘기면_보관함에_두고_버리지_않는다() throws Exception {
        when(reservationRepository.transitionStatus(any(), any(), any(), any(), any()))
                .thenThrow(new RuntimeException("dynamo down"));
        QueueEnvelope env = envelope("R4");

        for (int i = 0; i <= DlqIngestWorker.MAX_REDRIVES; i++) {
            worker.handle(env);
            if (queue.deadLetterSize() > 0) {
                env = queue.takeDeadLetter();
            }
        }

        assertEquals(1, queue.parkedSize());
        assertEquals(0, queue.deadLetterSize());
        assertEquals("R4", queue.parked().get(0).message().reservationId());
        assertEquals(0, dlqRepository.findByStatus(DlqStatus.QUARANTINED).size());
    }
}