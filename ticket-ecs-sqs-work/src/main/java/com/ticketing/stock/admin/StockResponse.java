package com.ticketing.stock.admin;

import com.ticketing.stock.StockInfo;

/**
 * 재고 조회 응답.
 *
 * @param remaining DynamoDB 샤드 합계 기준 실제 잔여 재고 (캐시를 거치지 않음)
 */
public record StockResponse(String ticketItemId, int totalQuantity, int shardCount, long remaining,
                            String registeredAt) {

    static StockResponse of(StockInfo info, long remaining) {
        return new StockResponse(info.ticketItemId(), info.totalQuantity(), info.shardCount(), remaining,
                info.registeredAt());
    }
}
