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
        DlqIngestWorker worker = new DlqIngestWorker(queue, dlqRepository, reservationRepository, 0);

        worker.handle(envelope("R1"));

        assertEquals(1, dlqRepository.findByStatus(DlqStatus.QUARANTINED).size());
        verify(reservationRepository, times(2)).transitionStatus(any(), any(), any(), any(), any());
    }

    @Test
    void 끝까지_실패하면_예외를_던지지_않고_이벤트도_만들지_않는다() throws Exception {
        when(reservationRepository.transitionStatus(any(), any(), any(), any(), any()))
                .thenThrow(new RuntimeException("dynamo down"));
        DlqIngestWorker worker = new DlqIngestWorker(queue, dlqRepository, reservationRepository, 0);

        assertDoesNotThrow(() -> worker.handle(envelope("R2")));

        assertEquals(0, dlqRepository.findByStatus(DlqStatus.QUARANTINED).size());
        verify(reservationRepository, times(DlqIngestWorker.MAX_ATTEMPTS))
                .transitionStatus(any(), any(), any(), any(), any());
    }
}