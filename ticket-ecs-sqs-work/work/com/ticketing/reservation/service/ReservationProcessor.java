package com.ticketing.reservation.service;

import com.ticketing.messaging.ReservationMessage;
import com.ticketing.reservation.domain.Reservation;
import com.ticketing.reservation.domain.ReservationStatus;
import com.ticketing.reservation.repository.ReservationRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import java.time.Instant;
import java.time.Duration;

@Service
@RequiredArgsConstructor
public class ReservationProcessor {
    private final ReservationRepository repository;
    private final StockService stockService;

    @Value("${app.reservation.expiry-minutes:10}")
    private int expiryMinutes;

    public void process(ReservationMessage m) {
        // 1) PENDING 선점 및 멱등성 체크
        Reservation r = repository.findById(m.reservationId())
            .orElseThrow(() -> new RuntimeException("Reservation not found: " + m.reservationId()));

        if (r.getStatus() != ReservationStatus.PENDING) {
            return; // 이미 처리됨
        }

        // 2) Stock 차감
        boolean success = stockService.deduct(m.reservationId(), m.ticketItemId(), m.quantity());

        if (success) {
            // 3) 성공 시 CONFIRMED로 전이
            Instant expiresAt = Instant.now().plus(Duration.ofMinutes(expiryMinutes));
            boolean transitioned = repository.transition(m.reservationId(), ReservationStatus.PENDING, 
                ReservationStatus.CONFIRMED, expiresAt, null);
            if (!transitioned) {
                // 원자적 전이 실패 시 (다른 스레드가 먼저 처리) 멱등성 보장을 위해 무시하거나 로그
            }
        } else {
            // 4) 실패 시 FAILED로 전이
            repository.transition(m.reservationId(), ReservationStatus.PENDING, 
                ReservationStatus.FAILED, null, "OUT_OF_STOCK");
        }
        
        // 5) 예외는 별도 catch 없이 전파하여 SQS 재시도 유도
    }
}
