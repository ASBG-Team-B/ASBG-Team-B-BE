package com.ticketing.infra.dynamo;

/**
 * DynamoDB 속성(컬럼) 이름과 키 규칙. ERD(DynamoDB 기준) 문서와 같은 이름을 씁니다.
 */
public final class Attr {

    private Attr() {
    }

    // 공통
    public static final String RESERVATION_ID = "reservation_id";
    public static final String TICKET_ITEM_ID = "ticket_item_id";
    public static final String QUANTITY = "quantity";
    public static final String STATUS = "status";
    public static final String CREATED_AT = "created_at";
    public static final String UPDATED_AT = "updated_at";

    // ① reservations
    public static final String USER_ID = "user_id";
    public static final String EXPIRES_AT = "expires_at";
    /** FAILED·CANCELLED_RESTORED 등일 때 사유 (예: SOLD_OUT, QUEUE_UNAVAILABLE, PAYMENT_FAILED) */
    public static final String FAIL_REASON = "fail_reason";
    /** "내 예매 목록"용 GSI (user_id, updated_at) */
    public static final String USER_INDEX = "user_id-updated_at-index";
    /** 만료 스케줄러용 GSI (status, expires_at). 기한이 지난 CONFIRMED 예매를 찾음 */
    public static final String EXPIRY_INDEX = "status-expires_at-index";

    // ④ ticket_stock
    public static final String PK = "pk";
    public static final String SHARD_NO = "shard_no";
    public static final String REMAINING = "remaining";
    public static final String SHARD_COUNT = "shard_count";
    public static final String TOTAL_QUANTITY = "total_quantity";

    // ⑤ stock_deductions
    /** 차감한 샤드별 수량. Map(샤드 pk → 수량), 예: {"T100#1": 1, "T100#3": 1}. 복구할 때 이대로 되돌림 */
    public static final String ALLOCATIONS = "allocations";

    // ② stock_restore_logs
    public static final String RESTORED_QUANTITY = "restored_quantity";
    public static final String RESTORE_REASON = "restore_reason";
    public static final String RESTORED_AT = "restored_at";

    /** 샤드 아이템 키. 예: T100#3 */
    public static String shardPk(String ticketItemId, int shardNo) {
        return ticketItemId + "#" + shardNo;
    }

    /** 메타 아이템 키. 예: T100#META */
    public static String metaPk(String ticketItemId) {
        return ticketItemId + "#META";
    }
}
