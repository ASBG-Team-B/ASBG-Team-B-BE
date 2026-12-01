package com.ticketing.worker;

import com.ticketing.messaging.ReservationMessage;
import com.ticketing.reservation.domain.Reservation;
import com.ticketing.reservation.domain.ReservationStatus;
import com.ticketing.reservation.repository.ReservationRepository;
import com.ticketing.stock.DeductResult;
import com.ticketing.stock.RetryableStockException;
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

    public ReservationProcessor(
            ReservationRepository repository,
            StockService stockService,
            PaymentProperties paymentProperties
    ) {
        this.repository = repository;
        this.stockService = stockService;
        this.paymentProperties = paymentProperties;
    }

    public void process(ReservationMessage m) {
        switch (m.eventType()) {
            case RESERVATION_REQUESTED -> handleRequested(m);
            case EXPIRED, RESTORE_REQUIRED -> log.info(
                    "후속 이벤트 수신: eventType={}, reservationId={}",
                    m.eventType(), m.reservationId()
            );
        }
    }

    private void handleRequested(ReservationMessage m) {
        String id = m.reservationId();

        Optional<Reservation> found = repository.findById(id);
        if (found.isEmpty() || found.get().getStatus() != ReservationStatus.PENDING) {
            log.warn("처리 스킵(PENDING 아님/없음): reservationId={}, traceId={}", id, m.traceId());
            return;
        }

        Instant expiresAt = Instant.now().plus(paymentProperties.timeout());

        try {
            DeductResult result = stockService.deduct(id, m.ticketItemId(), m.quantity(), expiresAt);
            switch (result) {
                case CONFIRMED -> log.info("예매 확정 처리 완료: reservationId={}, expiresAt={}, traceId={}",
                        id, expiresAt, m.traceId());
                case SOLD_OUT -> log.info("품절로 실패 처리 완료: reservationId={}, traceId={}",
                        id, m.traceId());
                case ALREADY_PROCESSED -> log.info("이미 처리된 예매 스킵: reservationId={}, traceId={}",
                        id, m.traceId());
                case RESERVATION_NOT_FOUND -> log.warn("예매 건 없음 스킵: reservationId={}, traceId={}",
                        id, m.traceId());
            }
        } catch (RetryableStockException e) {
            log.warn("재시도 가능한 재고 차감 오류 발생: reservationId={}, traceId={}",
                    id, m.traceId(), e);
            throw e;
        }
    }
}