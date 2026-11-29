package com.ticketing.worker;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.ticketing.messaging.EventType;
import com.ticketing.messaging.ReservationMessage;
import com.ticketing.reservation.domain.Reservation;
import com.ticketing.reservation.domain.ReservationStatus;
import com.ticketing.reservation.repository.InMemoryReservationRepository;
import com.ticketing.reservation.repository.ReservationRepository;
import com.ticketing.stock.StockService;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class ReservationProcessorTest {

    ReservationRepository repository = new InMemoryReservationRepository();
    StockService stockService = mock(StockService.class);
    ReservationProcessor processor = new ReservationProcessor(
            repository, stockService, new PaymentProperties(Duration.ofMinutes(10)));

    private ReservationMessage savePending(String id) {
        repository.insertIfAbsent(new Reservation(id, "U1", "ITEM-1", 2));
        return new ReservationMessage("RESERVATION_EVENT", 1, id + "#RESERVATION_REQUESTED#1",
                id, "ITEM-1", List.of(), "U1", 2, EventType.RESERVATION_REQUESTED,
                null, Instant.now(), "trace-1");
    }

    @Test
    void 같은_메시지를_두번_처리해도_한번만_확정되고_만료시각이_채워진다() {
        when(stockService.deduct(any(), any(), anyInt())).thenReturn(true);
        ReservationMessage m = savePending("R1");

        processor.process(m);
        processor.process(m);

        Reservation r = repository.findById("R1").orElseThrow();
        assertEquals(ReservationStatus.CONFIRMED, r.getStatus());
        assertNotNull(r.getExpiresAt());
        verify(stockService, times(1)).deduct("R1", "ITEM-1", 2);
    }

    @Test
    void 재고가_없으면_FAILED_OUT_OF_STOCK() {
        when(stockService.deduct(any(), any(), anyInt())).thenReturn(false);
        processor.process(savePending("R2"));

        Reservation r = repository.findById("R2").orElseThrow();
        assertEquals(ReservationStatus.FAILED, r.getStatus());
        assertEquals("OUT_OF_STOCK", r.getFailReason());
    }

    @Test
    void 차감_중_예외가_나면_PENDING을_유지하고_예외를_전파한다() {
        when(stockService.deduct(any(), any(), anyInt())).thenThrow(new RuntimeException("dynamo down"));
        ReservationMessage m = savePending("R3");

        assertThrows(RuntimeException.class, () -> processor.process(m));
        assertEquals(ReservationStatus.PENDING, repository.findById("R3").orElseThrow().getStatus());
    }
}