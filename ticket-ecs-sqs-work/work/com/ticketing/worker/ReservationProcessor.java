package com.ticketing.worker;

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

        // 1) 중복 메시지 방어: PENDING이 아니면 차감하지 않고 종료
        Optional<Reservation> found = repository.findById(id);
        if (found.isEmpty() || found.get().getStatus() != ReservationStatus.PENDING) {
            log.warn("처리 스킵(PENDING 아님/없음): reservationId={}, traceId={}", id, m.traceId());
            return;
        }

        // 2) 재고 차감 (reservationId 기준 멱등 계약)
        boolean deducted = stockService.deduct(id, m.ticketItemId(), m.quantity());

        // 3) 차감 성공 후에만 CONFIRMED, 품절이면 FAILED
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