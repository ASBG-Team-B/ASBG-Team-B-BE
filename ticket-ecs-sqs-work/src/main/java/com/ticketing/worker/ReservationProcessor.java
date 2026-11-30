package com.ticketing.worker;

import com.ticketing.messaging.ReservationMessage;
import com.ticketing.stock.DeductResult;
import com.ticketing.stock.StockService;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

@Service
public class ReservationProcessor {

    private static final Logger log = LoggerFactory.getLogger(ReservationProcessor.class);

    private final StockService stockService;
    private final PaymentProperties paymentProperties;

    public ReservationProcessor(StockService stockService, PaymentProperties paymentProperties) {
        this.stockService = stockService;
        this.paymentProperties = paymentProperties;
    }

    /**
     * @return true  = 처리 완료, 메시지 삭제(ack)
     * @throws com.ticketing.stock.RetryableDeductionException 던지면 메시지를 삭제하지 않는다(재전달 → DLQ)
     */
    public boolean process(ReservationMessage m) {
        switch (m.eventType()) {
            case RESERVATION_REQUESTED -> {
                Instant expiresAt = Instant.now().plus(paymentProperties.timeout());
                DeductResult result = stockService.deduct(
                        m.reservationId(), m.ticketItemId(), m.quantity(), expiresAt);
                log.info("재고 차감 결과: reservationId={}, result={}, traceId={}",
                        m.reservationId(), result, m.traceId());
                return true;   // 4가지 결과 모두 삭제
            }
            default -> {
                log.info("후속 이벤트 수신: eventType={}, reservationId={}", m.eventType(), m.reservationId());
                return true;
            }
        }
    }
}