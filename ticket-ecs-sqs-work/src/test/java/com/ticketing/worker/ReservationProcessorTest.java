package com.ticketing.worker;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.ticketing.messaging.EventType;
import com.ticketing.messaging.ReservationMessage;
import com.ticketing.stock.DeductResult;
import com.ticketing.stock.RetryableDeductionException;
import com.ticketing.stock.StockService;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class ReservationProcessorTest {

    StockService stockService = mock(StockService.class);
    ReservationProcessor processor =
            new ReservationProcessor(stockService, new PaymentProperties(Duration.ofMinutes(10)));

    private ReservationMessage message(String id) {
        return new ReservationMessage("RESERVATION_EVENT", 1, id + "#RESERVATION_REQUESTED#1",
                id, "ITEM-1", List.of(), "U1", 2, EventType.RESERVATION_REQUESTED,
                null, Instant.now(), "trace-1");
    }

    @Test
    void 차감_결과가_CONFIRMED면_삭제하고_만료시각을_넘긴다() {
        when(stockService.deduct(any(), any(), anyInt(), any())).thenReturn(DeductResult.CONFIRMED);

        assertTrue(processor.process(message("R1")));
        verify(stockService).deduct(eq("R1"), eq("ITEM-1"), eq(2), argThat(t -> t.isAfter(Instant.now())));
    }

    @Test
    void SOLD_OUT_ALREADY_PROCESSED_NOT_FOUND도_모두_삭제한다() {
        for (DeductResult r : List.of(DeductResult.SOLD_OUT,
                DeductResult.ALREADY_PROCESSED, DeductResult.RESERVATION_NOT_FOUND)) {
            when(stockService.deduct(any(), any(), anyInt(), any())).thenReturn(r);
            assertTrue(processor.process(message("R2")), "삭제되어야 함: " + r);
        }
    }

    @Test
    void 재시도_가능_예외는_전파되어_메시지가_삭제되지_않는다() {
        when(stockService.deduct(any(), any(), anyInt(), any()))
                .thenThrow(new RetryableDeductionException("충돌", null));

        assertThrows(RetryableDeductionException.class, () -> processor.process(message("R3")));
    }

    @Test
    void 후속_이벤트는_차감_없이_삭제한다() {
        ReservationMessage m = new ReservationMessage("RESERVATION_EVENT", 1, "R4#EXPIRED#1",
                "R4", "ITEM-1", List.of(), "U1", 2, EventType.EXPIRED, null, Instant.now(), "t");

        assertTrue(processor.process(m));
        verifyNoInteractions(stockService);
    }
}