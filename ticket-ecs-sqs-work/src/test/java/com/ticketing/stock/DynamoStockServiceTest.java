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

    // ---- 코드래빗 #2: 여러 샤드에서 나눠 차감 ----

    @Test
    void 샤드마다_1장씩만_남아도_2장_요청은_여러_샤드에서_나눠_성공한다() {
        String ticket = newTicketId();
        inventory.initialize(ticket, 2, 2); // T#0=1, T#1=1
        String rid = pending(ticket, 2);

        assertThat(stockService.deduct(rid, ticket, 2, paymentDeadline())).isEqualTo(DeductResult.CONFIRMED);

        assertThat(statusOf(rid)).isEqualTo(ReservationStatus.CONFIRMED);
        assertThat(shardRemaining(Attr.shardPk(ticket, 0))).isZero();
        assertThat(shardRemaining(Attr.shardPk(ticket, 1))).isZero();
        assertThat(cache.getRemaining(ticket)).contains(0L);
    }

    @Test
    void 합계가_요청보다_적을_때만_매진이다() {
        String ticket = newTicketId();
        inventory.initialize(ticket, 3, 4); // 1, 1, 1, 0 → 합계 3
        String four = pending(ticket, 4);
        String three = pending(ticket, 3);

        assertThat(stockService.deduct(four, ticket, 4, paymentDeadline())).isEqualTo(DeductResult.SOLD_OUT);
        assertThat(cache.isSoldOut(ticket)).isFalse(); // 3장 남아 있으므로 매진 플래그는 꺼진 채
        assertThat(stockService.deduct(three, ticket, 3, paymentDeadline())).isEqualTo(DeductResult.CONFIRMED);
        assertThat(inventory.sumRemainingFromDb(ticket)).isZero();
    }

    @Test
    void 나눠_차감한_예매도_같은_메시지가_다시_오면_한_번만_빠진다() {
        String ticket = newTicketId();
        inventory.initialize(ticket, 4, 4);
        String rid = pending(ticket, 3);

        assertThat(stockService.deduct(rid, ticket, 3, paymentDeadline())).isEqualTo(DeductResult.CONFIRMED);
        assertThat(stockService.deduct(rid, ticket, 3, paymentDeadline())).isEqualTo(DeductResult.ALREADY_PROCESSED);
        assertThat(inventory.sumRemainingFromDb(ticket)).isEqualTo(1);
    }

    /** 2장씩 요청이 동시에 몰려도 재고 10장이 남김없이 정확히 팔려야 함 (샤드 4개 → 3,3,2,2 로 나뉘어 있음) */
    @Test
    void 두_장씩_동시에_몰려도_재고가_남지_않고_정확히_팔린다() throws Exception {
        String ticket = newTicketId();
        inventory.initialize(ticket, 10, 4);
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            ids.add(pending(ticket, 2));
        }

        Map<DeductResult, AtomicInteger> counts = new ConcurrentHashMap<>();
        ExecutorService pool = Executors.newFixedThreadPool(16);
        List<Future<?>> futures = new ArrayList<>();
        for (String rid : ids) {
            futures.add(pool.submit(() -> {
                while (true) {
                    try {
                        counts.computeIfAbsent(stockService.deduct(rid, ticket, 2, paymentDeadline()),
                                k -> new AtomicInteger()).incrementAndGet();
                        return;
                    } catch (RetryableStockException e) {
                        // 실제로는 SQS 재전달
                    }
                }
            }));
        }
        for (Future<?> f : futures) {
            f.get(2, TimeUnit.MINUTES);
        }
        pool.shutdown();

        assertThat(counts.get(DeductResult.CONFIRMED).get()).isEqualTo(5); // 10장 / 2장
        assertThat(counts.get(DeductResult.SOLD_OUT).get()).isEqualTo(25);
        assertThat(inventory.sumRemainingFromDb(ticket)).isZero(); // 팔 수 있는데 남은 표 없음
        for (int i = 0; i < 4; i++) {
            assertThat(shardRemaining(Attr.shardPk(ticket, i))).isZero();
        }
    }

    @Test
    void 나눠_차감_계획은_잔여가_많은_샤드부터_가져간다() {
        assertThat(DynamoStockService.planAllocation(Map.of("T#0", 1L, "T#1", 0L, "T#2", 3L), 2))
                .containsExactly(Map.entry("T#2", 2));
        assertThat(DynamoStockService.planAllocation(Map.of("T#0", 1L, "T#1", 1L, "T#2", 1L), 3))
                .containsOnlyKeys("T#0", "T#1", "T#2");
        assertThat(DynamoStockService.planAllocation(Map.of("T#0", 1L, "T#1", 1L), 3)).isNull();
    }

    // ---- 코드래빗 #1, #3: 캐시 ----

    @Test
    void 캐시_값이_음수가_되면_키를_지워_다음_조회_때_DynamoDB로_다시_채운다() {
        String ticket = newTicketId();
        inventory.initialize(ticket, 1, 1);
        // 다른 워커가 "이미 차감이 반영된 합계(0)"로 다시 채운 상황을 흉내냄
        stockService.deduct(pending(ticket, 1), ticket, 1, paymentDeadline());
        cache.setRemaining(ticket, 0);

        cache.decrement(ticket, 1); // 늦게 도착한 DECRBY

        assertThat(redis.hasKey(StockCache.remainingKey(ticket))).isFalse();
        assertThat(inventory.getRemaining(ticket)).isZero();
    }

    @Test
    void 매진_플래그는_TTL이_있어_잘못_켜져도_저절로_풀린다() {
        String ticket = newTicketId();
        inventory.initialize(ticket, 0, 1);

        assertThat(cache.isSoldOut(ticket)).isTrue();
        assertThat(redis.getExpire(StockCache.soldOutKey(ticket))).isBetween(1L, 30L);
    }
}
