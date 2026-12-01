package com.ticketing.stock;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.ticketing.reservation.domain.Reservation;
import com.ticketing.reservation.domain.ReservationStatus;
import com.ticketing.reservation.repository.DynamoReservationRepository;
import com.ticketing.reservation.repository.ReservationRepository;

/** InMemoryReservationRepository 와 같은 계약(insertIfAbsent / findById / transitionStatus)을 지키는지 확인 */
class DynamoReservationRepositoryTest extends DynamoTestBase {

    @Autowired
    ReservationRepository repository; // 예매 API·워커가 주입받는 것과 같은 빈

    @Test
    void dynamodb_모드에서는_DynamoReservationRepository가_주입된다() {
        assertThat(repository).isInstanceOf(DynamoReservationRepository.class);
    }

    @Test
    void 저장한_예매를_그대로_읽어온다() {
        String rid = UUID.randomUUID().toString();
        assertThat(repository.insertIfAbsent(new Reservation(rid, "U1", "ITEM-1", 2))).isTrue();

        Reservation r = repository.findById(rid).orElseThrow();
        assertThat(r.getUserId()).isEqualTo("U1");
        assertThat(r.getTicketItemId()).isEqualTo("ITEM-1");
        assertThat(r.getQuantity()).isEqualTo(2);
        assertThat(r.getStatus()).isEqualTo(ReservationStatus.PENDING);
        assertThat(r.getExpiresAt()).isNull();
        assertThat(r.getFailReason()).isNull();
        assertThat(r.getUpdatedAt()).isNotNull();
    }

    @Test
    void 같은_ID로_두_번_저장하면_두_번째는_false() {
        String rid = UUID.randomUUID().toString();
        assertThat(repository.insertIfAbsent(new Reservation(rid, "U1", "ITEM-1", 1))).isTrue();
        assertThat(repository.insertIfAbsent(new Reservation(rid, "U2", "ITEM-2", 3))).isFalse();
        assertThat(repository.findById(rid).orElseThrow().getUserId()).isEqualTo("U1");
    }

    @Test
    void 없는_예매는_빈값() {
        assertThat(repository.findById("없는-예매")).isEmpty();
    }

    @Test
    void 상태가_expected일_때만_전이되고_사유와_기한이_저장된다() {
        String rid = UUID.randomUUID().toString();
        repository.insertIfAbsent(new Reservation(rid, "U1", "ITEM-1", 1));

        // 접수 API의 SQS 발행 실패 경로와 같은 호출
        assertThat(repository.transitionStatus(rid, ReservationStatus.PENDING, ReservationStatus.FAILED,
                null, "QUEUE_UNAVAILABLE")).isTrue();
        assertThat(repository.transitionStatus(rid, ReservationStatus.PENDING, ReservationStatus.CONFIRMED,
                Instant.now(), null)).isFalse(); // 이미 FAILED

        Reservation r = repository.findById(rid).orElseThrow();
        assertThat(r.getStatus()).isEqualTo(ReservationStatus.FAILED);
        assertThat(r.getFailReason()).isEqualTo("QUEUE_UNAVAILABLE");
    }

    @Test
    void 전이할_때_expiresAt을_넘기면_저장된다() {
        String rid = UUID.randomUUID().toString();
        repository.insertIfAbsent(new Reservation(rid, "U1", "ITEM-1", 1));
        Instant deadline = Instant.parse("2026-12-01T05:10:00.123Z");

        repository.transitionStatus(rid, ReservationStatus.PENDING, ReservationStatus.CONFIRMED, deadline, null);

        assertThat(repository.findById(rid).orElseThrow().getExpiresAt()).isEqualTo(deadline);
    }

    @Test
    void 없는_예매는_전이되지_않는다() {
        assertThat(repository.transitionStatus("없는-예매", ReservationStatus.PENDING, ReservationStatus.FAILED,
                null, "X")).isFalse();
    }
}
