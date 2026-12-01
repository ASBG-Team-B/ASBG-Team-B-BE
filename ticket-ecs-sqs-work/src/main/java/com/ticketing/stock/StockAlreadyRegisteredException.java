package com.ticketing.stock;

/** 이미 재고가 등록된 티켓을 다시 등록하려 할 때 (재등록하면 팔린 재고가 덮어써지므로 막음) */
public class StockAlreadyRegisteredException extends RuntimeException {

    public StockAlreadyRegisteredException(String ticketItemId) {
        super("이미 재고가 등록된 티켓입니다: " + ticketItemId);
    }
}
