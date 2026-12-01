package com.ticketing.messaging;

/** 큐에 들어 있는 메시지 + 수신 횟수 (SQS의 ApproximateReceiveCount 대응) */
public class QueueEnvelope {
    private final ReservationMessage message;
    private int receiveCount;
    private int redriveCount;

    public QueueEnvelope(ReservationMessage message) {
        this.message = message;
    }

    public ReservationMessage message() { return message; }
    public int receiveCount() { return receiveCount; }
    /** DLQ 적재가 실패해 다시 큐에 되돌려진 횟수 */
    public int redriveCount() { return redriveCount; }
    void increaseReceiveCount() { receiveCount++; }
    void increaseRedriveCount() { redriveCount++; }
}