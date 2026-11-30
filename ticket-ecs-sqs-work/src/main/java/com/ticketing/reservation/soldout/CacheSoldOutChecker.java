package com.ticketing.reservation.soldout;

import com.ticketing.stock.cache.StockCache;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "ticketing.storage", havingValue = "dynamodb")
public class CacheSoldOutChecker implements SoldOutChecker {

    private static final Logger log = LoggerFactory.getLogger(CacheSoldOutChecker.class);

    private final StockCache cache;

    public CacheSoldOutChecker(StockCache cache) {
        this.cache = cache;
    }

    @Override
    public boolean isSoldOut(String ticketItemId) {
        try {
            return cache.isSoldOut(ticketItemId);
        } catch (Exception e) {
            // 캐시 장애로 예매를 막지 않는다. 워커(DynamoDB)가 최종 판단한다.
            log.warn("매진 캐시 조회 실패, 통과시킴: ticketItemId={}, cause={}", ticketItemId, e.toString());
            return false;
        }
    }
}