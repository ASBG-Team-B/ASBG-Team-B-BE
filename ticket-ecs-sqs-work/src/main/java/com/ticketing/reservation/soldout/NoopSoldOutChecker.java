package com.ticketing.reservation.soldout;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "ticketing.storage", havingValue = "memory", matchIfMissing = true)
public class NoopSoldOutChecker implements SoldOutChecker {
    @Override
    public boolean isSoldOut(String ticketItemId) {
        return false;
    }
}