package com.ticketing.infra.dynamo;

import java.util.List;

import software.amazon.awssdk.services.dynamodb.model.CancellationReason;
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException;

/**
 * 트랜잭션 취소 사유(CancellationReasons) 해석 도우미.
 *
 * <p>조건 실패가 아닌 취소에는 TransactionConflict(다른 요청과 같은 아이템을 동시에 수정) 말고도
 * ProvisionedThroughputExceeded·ThrottlingError(처리량 제한) 등이 있습니다. 재시도는 둘 다 하지만,
 * 지표의 {@code conflicts} 는 실제 충돌만 세야 샤드 수별 비교가 맞습니다.</p>
 */
public final class TransactionCancellations {

    public static final String TRANSACTION_CONFLICT = "TransactionConflict";

    private TransactionCancellations() {
    }

    /** 취소 사유 중 하나라도 TransactionConflict 이면 true */
    public static boolean hasConflict(TransactionCanceledException e) {
        List<CancellationReason> reasons = e.cancellationReasons();
        return reasons != null && reasons.stream().anyMatch(r -> TRANSACTION_CONFLICT.equals(r.code()));
    }
}
