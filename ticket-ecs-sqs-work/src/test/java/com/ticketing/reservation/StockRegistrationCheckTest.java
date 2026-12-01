package com.ticketing.reservation;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.ticketing.common.exception.BusinessException;
import com.ticketing.common.exception.ErrorCode;
import com.ticketing.messaging.InMemoryQueuePublisher;
import com.ticketing.reservation.dto.ReservationCreateRequest;
import com.ticketing.reservation.registration.InventoryStockRegistrationChecker;
import com.ticketing.reservation.repository.ReservationRepository;
import com.ticketing.reservation.service.ReservationService;
import com.ticketing.stock.StockInventoryService;
import java.util.List;
import org.junit.jupiter.api.Test;

class StockRegistrationCheckTest {

    ReservationRepository repository = mock(ReservationRepository.class);
    InMemoryQueuePublisher queue = new InMemoryQueuePublisher(3);
    ReservationCreateRequest req = new ReservationCreateRequest("ITEM-1", List.of(), 1);

    @Test
    void 등록된_티켓은_저장하고_큐에_발행한다() {
        ReservationService service = new ReservationService(repository, queue, id -> false, id -> true);

        assertNotNull(service.accept("U1", req).reservationId());

        verify(repository).insertIfAbsent(any());
        assertEquals(1, queue.size());
    }

    @Test
    void 미등록_티켓은_저장과_발행_없이_거절한다() {
        ReservationService service = new ReservationService(repository, queue, id -> false, id -> false);

        BusinessException e = assertThrows(BusinessException.class, () -> service.accept("U1", req));

        assertEquals(ErrorCode.STOCK_NOT_FOUND, e.errorCode());
        verifyNoInteractions(repository);
        assertEquals(0, queue.size());
    }

    @Test
    void 조회가_실패하면_통과시킨다() {
        StockInventoryService inventory = mock(StockInventoryService.class);
        when(inventory.isRegistered("ITEM-1")).thenThrow(new RuntimeException("timeout"));

        assertTrue(new InventoryStockRegistrationChecker(inventory).isRegistered("ITEM-1"));
    }
}