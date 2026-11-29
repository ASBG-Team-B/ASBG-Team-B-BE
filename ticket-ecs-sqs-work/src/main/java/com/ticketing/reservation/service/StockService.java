package com.ticketing.reservation.service;

public interface StockService {
    /**
     * @return true if successful, false if out of stock
     */
    boolean deduct(String reservationId, String ticketItemId, int quantity);
}
