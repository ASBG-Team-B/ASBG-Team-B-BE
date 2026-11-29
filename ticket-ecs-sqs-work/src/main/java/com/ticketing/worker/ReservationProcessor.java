package com.ticketing.worker;

import com.ticketing.messaging.ReservationMessage;
import com.ticketing.reservation.domain.Reservation;
import com.ticketing.reservation.domain.ReservationStatus;
import com.ticketing.reservation.repository.ReservationRepository;
import com.ticketing.stock.StockService;
import java.time.Instant;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

@Service
public class ReservationProcessor {

    private static final Logger log = LoggerFactory.getLogger(ReservationProcessor.class);

    private final ReservationRepository repository;
    private final StockService stockService;
    private final PaymentProperties paymentProperties;

    public ReservationProcessor(ReservationRepository repository,
                                StockService stockService,
                                PaymentProperties paymentProperties) {
        this.repository = repository;
        this.stockService = stockService;
        this.paymentProperties = paymentProperties;
    }

    public void process(ReservationMessage m) {
        switch (m.eventType()) {
            case RESERVATION_REQUESTED -> handleRequested(m);
            case EXPIRED, RESTORE_REQUIRED ->
                log.info("후속 이벤트 수신: eventType={}, reservationId={}", m.eventType(), m.reservationId());
        }
    }

    private void handleRequested(ReservationMessage m) {
        String id = m.reservationId();

        Optional<Reservation> found = repository.findById(id);
        if (found.isEmpty() || found.get().getStatus() != ReservationStatus.PENDING) {
            log.warn("처리 스킵(PENDING 아님/없음): reservationId={}, traceId={}", id, m.traceId());
            return;
        }

        boolean deducted = stockService.deduct(id, m.ticketItemId(), m.quantity());

        if (deducted) {
            Instant expiresAt = Instant.now().plus(paymentProperties.timeout());
            boolean ok = repository.transitionStatus(id, ReservationStatus.PENDING,
                    ReservationStatus.CONFIRMED, expiresAt, null);
            log.info("예매 확정: reservationId={}, updated={}, traceId={}", id, ok, m.traceId());
        } else {
            repository.transitionStatus(id, ReservationStatus.PENDING,
                    ReservationStatus.FAILED, null, "OUT_OF_STOCK");
            log.info("품절로 실패 처리: reservationId={}, traceId={}", id, m.traceId());
        }
    }
}