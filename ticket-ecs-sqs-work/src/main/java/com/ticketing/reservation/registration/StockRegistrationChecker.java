package com.ticketing.reservation.registration;

/** 접수 전 재고 등록 여부 확인. */
public interface StockRegistrationChecker {
    boolean isRegistered(String ticketItemId);
}