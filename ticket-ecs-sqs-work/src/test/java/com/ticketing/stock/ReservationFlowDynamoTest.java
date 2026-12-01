package com.ticketing.stock;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.ticketing.reservation.domain.ReservationStatus;
import com.ticketing.reservation.dto.ReservationCreateRequest;
import com.ticketing.reservation.dto.ReservationDetailResponse;
import com.ticketing.reservation.service.ReservationService;

/**
 * 수아 님 흐름 그대로: 접수 API(ReservationService.accept) → 큐 → 워커(ReservationSqsWorker) → DynamoStockService
 * 를 dynamodb 모드에서 끝까지 돌려 봅니다.
 */
class ReservationFlowDynamoTest extends DynamoTestBase {

    @Autowired
    ReservationService service;
    @Autowired
    StockInventoryService inventory;

    @Test
    void 접수하면_워커가_DynamoDB_재고를_차감하고_CONFIRMED가_된다() throws Exception {
        String ticket = newTicketId();
        inventory.initialize(ticket, 1, 1);

        String first = service.accept("U1", new ReservationCreateRequest(ticket, List.of(), 1)).reservationId();
        ReservationDetailResponse r1 = waitUntilProcessed("U1", first);

        assertThat(r1.status()).isEqualTo(ReservationStatus.CONFIRMED);
        assertThat(r1.expiresAt()).isAfter(Instant.now().plus(Duration.ofMinutes(9)));
        assertThat(inventory.sumRemainingFromDb(ticket)).isZero();

        // 재고 1장이 다 팔린 뒤의 접수 → FAILED(SOLD_OUT)
        String second = service.accept("U2", new ReservationCreateRequest(ticket, List.of(), 1)).reservationId();
        ReservationDetailResponse r2 = waitUntilProcessed("U2", second);

        assertThat(r2.status()).isEqualTo(ReservationStatus.FAILED);
        assertThat(r2.failReason()).isEqualTo("SOLD_OUT");
    }

    private ReservationDetailResponse waitUntilProcessed(String userId, String id) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            ReservationDetailResponse r = service.get(userId, id);
            if (r.status() != ReservationStatus.PENDING) {
                return r;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("워커가 10초 안에 처리하지 못했습니다: " + id);
    }
}
