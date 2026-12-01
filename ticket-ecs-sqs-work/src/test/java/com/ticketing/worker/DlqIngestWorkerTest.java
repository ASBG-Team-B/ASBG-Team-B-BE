package com.ticketing.worker;

import static org.junit.jupiter.api.Assertions.*;

import com.ticketing.dlq.DlqEvent;
import com.ticketing.dlq.DlqStatus;
import com.ticketing.dlq.InMemoryDlqEventRepository;
import com.ticketing.messaging.EventType;
import com.ticketing.messaging.InMemoryQueuePublisher;
import com.ticketing.messaging.QueueEnvelope;
import com.ticketing.messaging.ReservationMessage;
import com.ticketing.reservation.domain.Reservation;
import com.ticketing.reservation.domain.ReservationStatus;
import com.ticketing.reservation.repository.InMemoryReservationRepository;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class DlqIngestWorkerTest {

    InMemoryQueuePublisher queue = new InMemoryQueuePublisher(3);
    InMemoryDlqEventRepository dlqRepository = new InMemoryDlqEventRepository();
    InMemoryReservationRepository reservationRepository = new InMemoryReservationRepository();
    DlqIngestWorker worker = new DlqIngestWorker(queue, dlqRepository, reservationRepository);

    private QueueEnvelope envelope(String id) throws Exception {
        queue.publish(new ReservationMessage("RESERVATION_EVENT", 1, id + "#RESERVATION_REQUESTED#1",
                id, "ITEM-1", List.of(), "U1", 2, EventType.RESERVATION_REQUESTED,
                null, Instant.now(), "trace-1"));
        return queue.receive();
    }

    @Test
    void DLQ_메시지는_QUARANTINED로_적재되고_PENDING_예매는_FAILED가_된다() throws Exception {
        reservationRepository.insertIfAbsent(new Reservation("R1", "U1", "ITEM-1", 2));

        worker.ingest(envelope("R1"));

        List<DlqEvent> events = dlqRepository.findByStatus(DlqStatus.QUARANTINED);
        assertEquals(1, events.size());
        assertEquals("R1", events.get(0).getReservationId());

        Reservation r = reservationRepository.findById("R1").orElseThrow();
        assertEquals(ReservationStatus.FAILED, r.getStatus());
        assertEquals("WORKER_ERROR", r.getFailReason());
    }

    @Test
    void 이미_CONFIRMED인_예매는_상태를_바꾸지_않고_DLQ에만_적재한다() throws Exception {
        reservationRepository.insertIfAbsent(new Reservation("R2", "U1", "ITEM-1", 2));
        reservationRepository.transitionStatus("R2", ReservationStatus.PENDING,
                ReservationStatus.CONFIRMED, Instant.now().plusSeconds(600), null);

        worker.ingest(envelope("R2"));

        assertEquals(1, dlqRepository.findByStatus(DlqStatus.QUARANTINED).size());
        assertEquals(ReservationStatus.CONFIRMED,
                reservationRepository.findById("R2").orElseThrow().getStatus());
    }

    @Test
    void 조건부_전이는_QUARANTINED에서만_REDRIVING으로_선점된다() throws Exception {
        reservationRepository.insertIfAbsent(new Reservation("R3", "U1", "ITEM-1", 2));
        worker.ingest(envelope("R3"));
        long id = dlqRepository.findByStatus(DlqStatus.QUARANTINED).get(0).getDlqId();

        assertTrue(dlqRepository.transition(id, DlqStatus.QUARANTINED, DlqStatus.REDRIVING, "admin"));
        assertFalse(dlqRepository.transition(id, DlqStatus.QUARANTINED, DlqStatus.REDRIVING, "admin2"));
    }
}