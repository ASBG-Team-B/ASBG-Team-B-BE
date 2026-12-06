package com.ticketing.messaging;

/** 큐에 들어 있는 메시지 + 수신 횟수(SQS ApproximateReceiveCount) 및 SQS receiptHandle */
public class QueueEnvelope {
    private final ReservationMessage message;
    private final String receiptHandle;
    private int receiveCount;
    private int redriveCount;

    public QueueEnvelope(ReservationMessage message) {
        this(message, null, 0);
    }

    public QueueEnvelope(ReservationMessage message, String receiptHandle, int approximateReceiveCount) {
        this.message = message;
        this.receiptHandle = receiptHandle;
        this.receiveCount = Math.max(0, approximateReceiveCount);
    }

    public ReservationMessage message() { return message; }
    public String receiptHandle() { return receiptHandle; }
    public int receiveCount() { return receiveCount; }
    /** DLQ 적재가 실패해 다시 큐에 되돌려진 횟수 */
    public int redriveCount() { return redriveCount; }
    void increaseReceiveCount() { receiveCount++; }
    void increaseRedriveCount() { redriveCount++; }
}
