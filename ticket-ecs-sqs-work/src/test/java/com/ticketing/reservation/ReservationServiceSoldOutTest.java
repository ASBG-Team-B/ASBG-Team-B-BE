package com.ticketing.reservation;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.ticketing.common.exception.BusinessException;
import com.ticketing.common.exception.ErrorCode;
import com.ticketing.messaging.InMemoryQueuePublisher;
import com.ticketing.reservation.dto.ReservationCreateRequest;
import com.ticketing.reservation.repository.InMemoryReservationRepository;
import com.ticketing.reservation.service.ReservationService;
import com.ticketing.reservation.soldout.CacheSoldOutChecker;
import com.ticketing.stock.cache.StockCache;
import java.util.List;
import org.junit.jupiter.api.Test;

class ReservationServiceSoldOutTest {

    InMemoryReservationRepository repository = new InMemoryReservationRepository();
    InMemoryQueuePublisher queue = new InMemoryQueuePublisher(3);
    ReservationCreateRequest req = new ReservationCreateRequest("ITEM-1", List.of(), 1);

    @Test
    void 매진이면_409_CONFLICT이고_큐에_발행하지_않는다() {
        ReservationService service = new ReservationService(repository, queue, itemId -> true, itemId -> true);

        BusinessException e = assertThrows(BusinessException.class, () -> service.accept("U1", req));

        assertEquals(ErrorCode.CONFLICT, e.errorCode());
        assertEquals(0, queue.size());
    }

    @Test
    void 매진이_아니면_접수되고_큐에_발행된다() {
        ReservationService service = new ReservationService(repository, queue, itemId -> false, itemId -> true);

        assertNotNull(service.accept("U1", req).reservationId());
        assertEquals(1, queue.size());
    }

    @Test
    void 캐시_조회가_실패해도_예매를_막지_않는다() {
        StockCache cache = mock(StockCache.class);
        when(cache.isSoldOut(any())).thenThrow(new RuntimeException("redis down"));
        ReservationService service = new ReservationService(repository, queue, new CacheSoldOutChecker(cache), itemId -> true);

        assertNotNull(service.accept("U1", req).reservationId());
        assertEquals(1, queue.size());
    }
}