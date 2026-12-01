package com.ticketing.stock;

/** 티켓 재고 등록 정보 (ticket_stock 의 META 아이템) */
public record StockInfo(String ticketItemId, int totalQuantity, int shardCount, String registeredAt) {
}
