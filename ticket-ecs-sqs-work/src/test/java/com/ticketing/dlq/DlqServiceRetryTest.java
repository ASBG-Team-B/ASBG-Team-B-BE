package com.ticketing.dlq;

import static org.junit.jupiter.api.Assertions.*;

import com.ticketing.messaging.InMemoryQueuePublisher;
import com.ticketing.reservation.domain.Reservation;
import com.ticketing.reservation.domain.ReservationStatus;
import com.ticketing.reservation.repository.InMemoryReservationRepository;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class DlqServiceRetryTest {

    @Test
    void 발행_후_재조회가_실패해도_예매를_되돌리지_않는다() {
        InMemoryReservationRepository reservations = new InMemoryReservationRepository();
        InMemoryQueuePublisher queue = new InMemoryQueuePublisher(3);
        InMemoryDlqEventRepository dlq = new InMemoryDlqEventRepository() {
            int reads;

            @Override
            public Optional<DlqEvent> findById(long dlqId) {
                if (++reads > 1) {
                    throw new IllegalStateException("재조회 실패");
                }
                return super.findById(dlqId);
            }
        };
        reservations.insertIfAbsent(new Reservation("R1", "U1", "ITEM-1", 1));
        reservations.transitionStatus("R1", ReservationStatus.PENDING, ReservationStatus.FAILED,
                null, "WORKER_ERROR");
        DlqEvent event = dlq.create("R1", null, "WORKER_ERROR", "boom", 3);
        DlqService service = new DlqService(dlq, reservations, queue);

        assertThrows(IllegalStateException.class, () -> service.retry(event.getDlqId(), "admin"));

        assertEquals(ReservationStatus.PENDING, reservations.findById("R1").orElseThrow().getStatus());
        assertEquals(1, queue.size());
        assertEquals(DlqStatus.REDRIVEN, event.getStatus());
    }
}