package com.ticketing.reservation.registration;

import com.ticketing.stock.StockInventoryService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Slf4j
@Component
@ConditionalOnProperty(name = "ticketing.storage", havingValue = "dynamodb")
@RequiredArgsConstructor
public class InventoryStockRegistrationChecker implements StockRegistrationChecker {

    private final StockInventoryService inventory;

    @Override
    public boolean isRegistered(String ticketItemId) {
        try {
            return inventory.isRegistered(ticketItemId);
        } catch (Exception e) {
            // 확인할 수 없으면 미등록으로 단정하지 않고 통과
            log.warn("재고 등록 여부 조회 실패, 통과시킴: ticketItemId={}, requestId={}",
                    ticketItemId, MDC.get("requestId"), e);
            return true;
        }
    }
}