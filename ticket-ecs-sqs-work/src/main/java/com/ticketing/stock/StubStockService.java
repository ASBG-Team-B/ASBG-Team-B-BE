package com.ticketing.stock;

import com.ticketing.reservation.domain.Reservation;
import com.ticketing.reservation.domain.ReservationStatus;
import com.ticketing.reservation.repository.ReservationRepository;
import java.time.Instant;
import java.util.Optional;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * 로컬용: 같은 계약을 인메모리로 흉내낸다(재고는 무제한).
 * ticketing.storage=memory(기본)일 때만 사용. dynamodb 이면 DynamoStockService 가 대신 쓰입니다.
 */
@Component
@ConditionalOnProperty(name = "ticketing.storage", havingValue = "memory", matchIfMissing = true)
public class StubStockService implements StockService {

    private final ReservationRepository repository;

    public StubStockService(ReservationRepository repository) {
        this.repository = repository;
    }

    @Override
    public DeductResult deduct(String reservationId, String ticketItemId, int quantity, Instant expiresAt) {
        Optional<Reservation> found = repository.findById(reservationId);
        if (found.isEmpty()) {
            return DeductResult.RESERVATION_NOT_FOUND;
        }
        boolean changed = repository.transitionStatus(reservationId, ReservationStatus.PENDING,
                ReservationStatus.CONFIRMED, expiresAt, null);
        return changed ? DeductResult.CONFIRMED : DeductResult.ALREADY_PROCESSED;
    }
}