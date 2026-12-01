package com.ticketing.reservation.soldout;

/** 접수 전 매진 빠른 거절용. 판매 가능 여부의 최종 판단은 항상 워커(DynamoDB)가 한다. */
public interface SoldOutChecker {
    boolean isSoldOut(String ticketItemId);
}