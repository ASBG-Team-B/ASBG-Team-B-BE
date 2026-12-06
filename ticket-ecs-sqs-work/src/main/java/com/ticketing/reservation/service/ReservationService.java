package com.ticketing.reservation.service;

import com.ticketing.common.exception.BusinessException;
import com.ticketing.common.exception.ErrorCode;
import com.ticketing.messaging.MessagePublisher;
import com.ticketing.messaging.ReservationMessage;
import com.ticketing.reservation.domain.Reservation;
import com.ticketing.reservation.domain.ReservationStatus;
import com.ticketing.reservation.dto.ReservationAcceptResponse;
import com.ticketing.reservation.dto.ReservationCreateRequest;
import com.ticketing.reservation.dto.ReservationDetailResponse;
import com.ticketing.reservation.repository.ReservationRepository;
import com.ticketing.reservation.registration.StockRegistrationChecker;
import com.ticketing.reservation.soldout.SoldOutChecker;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.slf4j.MDC;
import com.ticketing.stock.metrics.StockMetrics;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class ReservationService {
    private final ReservationRepository repository;
    private final MessagePublisher publisher;
    private final SoldOutChecker soldOutChecker;
    private final StockRegistrationChecker stockRegistrationChecker;

    public ReservationAcceptResponse accept(String userId, ReservationCreateRequest req) {
        // 매진이면 PENDING 저장도 큐 발행도 하지 않고 바로 거절
        if (soldOutChecker.isSoldOut(req.ticketItemId())) {
            throw new BusinessException(ErrorCode.CONFLICT, "매진된 상품입니다.");
        }

        // 미등록 티켓도 저장·발행 없이 거절
        if (!stockRegistrationChecker.isRegistered(req.ticketItemId())) {
            throw new BusinessException(ErrorCode.STOCK_NOT_FOUND, "등록되지 않은 티켓입니다: " + req.ticketItemId());
        }

        String id = UUID.randomUUID().toString();
        repository.insertIfAbsent(new Reservation(id, userId, req.ticketItemId(), req.quantity()));
        try {
            publisher.publish(ReservationMessage.requested(id, userId, req, MDC.get("requestId"), MDC.get(StockMetrics.RUN_ID_MDC_KEY)));
        } catch (Exception e) {
            repository.transitionStatus(id, ReservationStatus.PENDING, ReservationStatus.FAILED, null, "QUEUE_UNAVAILABLE");
            throw new BusinessException(ErrorCode.QUEUE_UNAVAILABLE, "예매 요청을 접수하지 못했습니다.");
        }
        return new ReservationAcceptResponse(id);
    }

    public ReservationDetailResponse get(String userId, String id) {
        Reservation r = repository.findById(id)
            .filter(x -> x.getUserId().equals(userId))
            .orElseThrow(() -> new BusinessException(ErrorCode.RESERVATION_NOT_FOUND, "해당 예매 내역을 찾을 수 없습니다."));
        return new ReservationDetailResponse(r.getReservationId(), r.getStatus(),
            r.getExpiresAt(), r.getFailReason(), r.getUpdatedAt());
    }
}
