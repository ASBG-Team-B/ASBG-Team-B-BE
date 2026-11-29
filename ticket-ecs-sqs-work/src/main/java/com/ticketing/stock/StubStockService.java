package com.ticketing.stock;

import org.springframework.stereotype.Component;

@Component
public class StubStockService implements StockService {
    @Override
    public boolean deduct(String reservationId, String ticketItemId, int quantity) {
        return true;
    }
}