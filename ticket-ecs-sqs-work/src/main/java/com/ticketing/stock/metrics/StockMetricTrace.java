package com.ticketing.stock.metrics;

/**
 * 재고 차감·복구 한 번을 처리하는 동안 모으는 지표. 요청(스레드) 하나에서만 쓰므로 동기화하지 않습니다.
 * 처리가 끝나면 {@link StockMetrics#finish(StockMetricTrace, String)} 로 JSON 한 줄을 남깁니다.
 */
public final class StockMetricTrace {

    final String metric;
    final String reservationId;
    final long startNanos;
    String ticketItemId;
    Integer quantity;
    Integer shards;
    String reason;
    String path;
    int attempts;
    int conflicts;
    int shardMisses;
    int snapshotReads;

    StockMetricTrace(String metric, String reservationId, String ticketItemId, Integer quantity, long startNanos) {
        this.metric = metric;
        this.reservationId = reservationId;
        this.ticketItemId = ticketItemId;
        this.quantity = quantity;
        this.startNanos = startNanos;
    }

    /** DynamoDB 트랜잭션을 한 번 보냄 */
    public void attempt() {
        attempts++;
    }

    /** 다른 요청과 같은 아이템을 동시에 고쳐 트랜잭션이 취소됨 (TransactionConflict) */
    public void conflict() {
        conflicts++;
    }

    /** 고른 샤드의 재고가 부족해 다른 샤드로 넘어감 */
    public void shardMiss() {
        shardMisses++;
    }

    /** 모든 샤드를 스냅샷으로 다시 읽음 */
    public void snapshotRead() {
        snapshotReads++;
    }

    public void shards(int shards) {
        this.shards = shards;
    }

    /** single(한 샤드) / split(여러 샤드 나눠 차감) / replan(스냅샷으로 다시 계획) / none(차감 안 함) */
    public void path(String path) {
        this.path = path;
    }

    public void ticketItemId(String ticketItemId) {
        this.ticketItemId = ticketItemId;
    }

    public void quantity(int quantity) {
        this.quantity = quantity;
    }

    public void reason(String reason) {
        this.reason = reason;
    }
}
