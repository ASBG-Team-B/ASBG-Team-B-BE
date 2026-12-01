package com.ticketing.reservation.registration;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "ticketing.storage", havingValue = "memory", matchIfMissing = true)
public class NoopStockRegistrationChecker implements StockRegistrationChecker {
    @Override
    public boolean isRegistered(String ticketItemId) {
        return true;
    }
}