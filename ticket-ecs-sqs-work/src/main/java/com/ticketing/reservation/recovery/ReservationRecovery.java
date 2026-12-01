package com.ticketing.reservation.recovery;

import com.ticketing.stock.restore.RestoreReason;
import com.ticketing.stock.restore.RestoreResult;

/** 재고 복구 + 예매 상태 전이. 저장소 모드(dynamodb/memory)별로 구현이 다르다. */
public interface ReservationRecovery {
    RestoreResult recover(String reservationId, RestoreReason reason);
}