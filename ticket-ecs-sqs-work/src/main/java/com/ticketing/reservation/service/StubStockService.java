package com.ticketing.reservation.service;

import org.springframework.stereotype.Service;

@Service
public class StubStockService implements StockService {
    @Override
    public boolean deduct(String reservationId, String ticketItemId, int quantity) {
        return true;
    }
}
