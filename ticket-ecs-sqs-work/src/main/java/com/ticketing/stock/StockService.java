package com.ticketing.stock;

public interface StockService {
    boolean deduct(String reservationId, String ticketItemId, int quantity);
}