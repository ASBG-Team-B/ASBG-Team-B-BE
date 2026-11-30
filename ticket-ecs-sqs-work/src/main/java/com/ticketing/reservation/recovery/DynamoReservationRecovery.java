package com.ticketing.reservation.recovery;

import com.ticketing.stock.restore.RestoreReason;
import com.ticketing.stock.restore.RestoreResult;
import com.ticketing.stock.restore.StockRestoreService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "ticketing.storage", havingValue = "dynamodb")
public class DynamoReservationRecovery implements ReservationRecovery {

    private final StockRestoreService stockRestoreService;

    public DynamoReservationRecovery(StockRestoreService stockRestoreService) {
        this.stockRestoreService = stockRestoreService;
    }

    @Override
    public RestoreResult recover(String reservationId, RestoreReason reason) {
        return stockRestoreService.restore(reservationId, reason);
    }
}