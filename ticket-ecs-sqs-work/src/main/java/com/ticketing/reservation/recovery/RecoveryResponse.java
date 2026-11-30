package com.ticketing.reservation.recovery;

import com.ticketing.reservation.domain.ReservationStatus;
import com.ticketing.stock.restore.RestoreResult;

public record RecoveryResponse(String reservationId, RestoreResult result, ReservationStatus status) {}