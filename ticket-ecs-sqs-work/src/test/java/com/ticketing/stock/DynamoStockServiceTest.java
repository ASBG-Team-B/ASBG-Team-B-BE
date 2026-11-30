package com.ticketing.stock;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.ticketing.infra.dynamo.Attr;
import com.ticketing.reservation.domain.Reservation;
import com.ticketing.reservation.domain.ReservationStatus;
import com.ticketing.stock.cache.StockCache;

class DynamoStockServiceTest extends DynamoTestBase {

    @Autowired
    StockInventoryService inventory;
    @Autowired
    StockService stockService; // 워커가 주입받는 것과 같은 빈 (dynamodb 모드 → DynamoStockService)
    @Autowired
    StockCache cache;

    @Test
    void dynamodb_모드에서는_워커가_DynamoStockService를_주입받는다() {
        assertThat(stockService).isInstanceOf(DynamoStockService.class);
    }

    @Test
    void 재고는_샤드에_균등하게_나누고_나머지는_0번_샤드에() {
        String ticket = newTicketId();
        inventory.initialize(ticket, 10, 3);

        assertThat(shardRemaining(Attr.shardPk(ticket, 0))).isEqualTo(4);
        assertThat(shardRemaining(Attr.shardPk(ticket, 1))).isEqualTo(3);
        assertThat(shardRemaining(Attr.shardPk(ticket, 2))).isEqualTo(3);
        assertThat(inventory.sumRemainingFromDb(ticket)).isEqualTo(10);
    }

    @Test
    void 차감에_성공하면_CONFIRMED와_워커가_준_결제기한이_저장되고_재고와_캐시가_줄어든다() {
        String ticket = newTicketId();
        inventory.initialize(ticket, 5, 2);
        String rid = pending(ticket, 2);
        var deadline = paymentDeadline();

        DeductResult result = stockService.deduct(rid, ticket, 2, deadline);

        assertThat(result).isEqualTo(DeductResult.CONFIRMED);
        Reservation r = reservations.findById(rid).orElseThrow();
        assertThat(r.getStatus()).isEqualTo(ReservationStatus.CONFIRMED);
        assertThat(r.getExpiresAt().toEpochMilli()).isEqualTo(deadline.toEpochMilli());
        assertThat(inventory.sumRemainingFromDb(ticket)).isEqualTo(3);
        assertThat(cache.getRemaining(ticket)).contains(3L);
    }

    @Test
    void 같은_메시지가_두_번_와도_재고는_한_번만_빠진다() {
        String ticket = newTicketId();
        inventory.initialize(ticket, 5, 1);
        String rid = pending(ticket, 1);

        assertThat(stockService.deduct(rid, ticket, 1, paymentDeadline())).isEqualTo(DeductResult.CONFIRMED);
        assertThat(stockService.deduct(rid, ticket, 1, paymentDeadline())).isEqualTo(DeductResult.ALREADY_PROCESSED);

        assertThat(inventory.sumRemainingFromDb(ticket)).isEqualTo(4);
    }

    @Test
    void 재고가_모자라면_FAILED_SOLD_OUT이고_진짜_0장일_때만_매진_플래그() {
        String ticket = newTicketId();
        inventory.initialize(ticket, 1, 1);
        String first = pending(ticket, 1);
        String second = pending(ticket, 1);

        assertThat(stockService.deduct(first, ticket, 1, paymentDeadline())).isEqualTo(DeductResult.CONFIRMED);
        assertThat(cache.isSoldOut(ticket)).isFalse();
        assertThat(stockService.deduct(second, ticket, 1, paymentDeadline())).isEqualTo(DeductResult.SOLD_OUT);

        Reservation r = reservations.findById(second).orElseThrow();
        assertThat(r.getStatus()).isEqualTo(ReservationStatus.FAILED);
        assertThat(r.getFailReason()).isEqualTo("SOLD_OUT");
        assertThat(cache.isSoldOut(ticket)).isTrue();
    }

    @Test
    void PENDING_예매가_없으면_RESERVATION_NOT_FOUND이고_재고는_그대로() {
        String ticket = newTicketId();
        inventory.initialize(ticket, 3, 1);

        assertThat(stockService.deduct("없는-예매", ticket, 1, paymentDeadline()))
                .isEqualTo(DeductResult.RESERVATION_NOT_FOUND);
        assertThat(inventory.sumRemainingFromDb(ticket)).isEqualTo(3);
    }

    @Test
    void 캐시가_비면_DynamoDB_샤드_합계로_다시_채운다() {
        String ticket = newTicketId();
        inventory.initialize(ticket, 7, 3);
        redis.delete(StockCache.remainingKey(ticket));

        assertThat(inventory.getRemaining(ticket)).isEqualTo(7);
        assertThat(redis.opsForValue().get(StockCache.remainingKey(ticket))).isEqualTo("7");
        assertThat(redis.getExpire(StockCache.remainingKey(ticket))).isBetween(1L, 30L);
    }

    @Test
    void 캐시_키가_없을_때는_차감해도_음수_키를_만들지_않는다() {
        String ticket = newTicketId();
        inventory.initialize(ticket, 3, 1);
        redis.delete(StockCache.remainingKey(ticket));

        stockService.deduct(pending(ticket, 1), ticket, 1, paymentDeadline());

        assertThat(redis.hasKey(StockCache.remainingKey(ticket))).isFalse();
        assertThat(inventory.getRemaining(ticket)).isEqualTo(2);
    }

    /**
     * 핵심 시나리오: 재고 100장에 1,000명이 동시에 몰림 → 정확히 100명만 성공해야 함 (초과 판매 0건)
     */
    @Test
    void 재고_100장에_1000명이_동시에_몰려도_정확히_100장만_판매된다() throws Exception {
        String ticket = newTicketId();
        int stock = 100;
        int requests = 1000;
        inventory.initialize(ticket, stock, 4);

        List<String> ids = new ArrayList<>();
        for (int i = 0; i < requests; i++) {
            ids.add(pending(ticket, 1));
        }

        Map<DeductResult, AtomicInteger> counts = new ConcurrentHashMap<>();
        AtomicInteger redeliveries = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(32); // 워커 32개가 동시에 처리하는 상황
        List<Future<?>> futures = new ArrayList<>();
        long startedAt = System.nanoTime();
        for (String rid : ids) {
            futures.add(pool.submit(() -> {
                while (true) {
                    try {
                        DeductResult r = stockService.deduct(rid, ticket, 1, paymentDeadline());
                        counts.computeIfAbsent(r, k -> new AtomicInteger()).incrementAndGet();
                        return;
                    } catch (RetryableStockException e) {
                        redeliveries.incrementAndGet(); // 실제로는 SQS가 다시 보내 줌
                    }
                }
            }));
        }
        for (Future<?> f : futures) {
            f.get(2, TimeUnit.MINUTES);
        }
        pool.shutdown();
        long elapsedMs = (System.nanoTime() - startedAt) / 1_000_000;

        Map<DeductResult, Integer> summary = new EnumMap<>(DeductResult.class);
        counts.forEach((k, v) -> summary.put(k, v.get()));
        System.out.printf("%n[동시성 테스트] 재고 %d장, 요청 %d건, 샤드 4개, 워커 32개 → 결과 %s, 재전달 %d회, %dms%n%n",
                stock, requests, summary, redeliveries.get(), elapsedMs);

        assertThat(summary.get(DeductResult.CONFIRMED)).isEqualTo(stock);
        assertThat(summary.get(DeductResult.SOLD_OUT)).isEqualTo(requests - stock);
        assertThat(inventory.sumRemainingFromDb(ticket)).isZero();
        for (int i = 0; i < 4; i++) {
            assertThat(shardRemaining(Attr.shardPk(ticket, i))).isZero(); // 음수 샤드 없음
        }
        long confirmedInDb = ids.stream().filter(id -> statusOf(id) == ReservationStatus.CONFIRMED).count();
        assertThat(confirmedInDb).isEqualTo(stock);
        assertThat(cache.isSoldOut(ticket)).isTrue();
        assertThat(inventory.getRemaining(ticket)).isZero();
    }
}
