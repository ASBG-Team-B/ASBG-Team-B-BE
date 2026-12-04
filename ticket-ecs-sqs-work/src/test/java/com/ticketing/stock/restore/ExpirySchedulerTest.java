package com.ticketing.stock.restore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.ticketing.reservation.repository.DynamoReservationRepository;
import com.ticketing.stock.RetryableStockException;

/** 만료 스케줄러의 집계·예외 처리 (DynamoDB 없이 가짜 객체로) */
class ExpirySchedulerTest {

    private final DynamoReservationRepository reservations = mock(DynamoReservationRepository.class);
    private final StockRestoreService restore = mock(StockRestoreService.class);
    private final ExpiryScheduler scheduler = new ExpiryScheduler(reservations, restore, 100);

    @Test
    void 한_건이_실패해도_나머지는_계속_처리하고_결과를_센다() {
        Instant now = Instant.parse("2026-12-04T00:00:00Z");
        when(reservations.findExpiredConfirmedIds(now, 100)).thenReturn(List.of("r1", "r2", "r3", "r4", "r5"));
        when(restore.restore("r1", RestoreReason.EXPIRED)).thenReturn(RestoreResult.RESTORED);
        when(restore.restore("r2", RestoreReason.EXPIRED)).thenThrow(new RetryableStockException("충돌", null));
        when(restore.restore("r3", RestoreReason.EXPIRED)).thenReturn(RestoreResult.ALREADY_RESTORED);
        when(restore.restore("r4", RestoreReason.EXPIRED)).thenThrow(new IllegalStateException("샤드 없음"));
        when(restore.restore("r5", RestoreReason.EXPIRED)).thenReturn(RestoreResult.RESTORED);

        ExpiryScheduler.ExpiryRunResult result = scheduler.runOnce(now);

        // r2(쓰기 충돌)는 일시적이라 보류하지 않고, r4(데이터 오류)만 보류
        assertThat(result).isEqualTo(new ExpiryScheduler.ExpiryRunResult(5, 2, 1, 2, 1));
        verify(restore).restore("r5", RestoreReason.EXPIRED); // 실패 뒤의 건도 처리됨
    }

    @Test
    void 계속_실패하는_예매가_배치를_채워도_다음_주기에는_그_뒤의_예매까지_처리한다() {
        ExpiryScheduler small = new ExpiryScheduler(reservations, restore, 2, Duration.ofMinutes(5));
        Instant t0 = Instant.parse("2026-12-04T00:00:00Z");
        Instant t1 = t0.plusSeconds(60);
        Instant afterBackoff = t0.plus(Duration.ofMinutes(6));
        // 기한이 가장 오래된 bad1, bad2 는 차감 기록이 망가져 항상 실패
        when(restore.restore("bad1", RestoreReason.EXPIRED)).thenThrow(new IllegalStateException("샤드 없음"));
        when(restore.restore("bad2", RestoreReason.EXPIRED)).thenThrow(new IllegalStateException("샤드 없음"));
        when(restore.restore("good", RestoreReason.EXPIRED)).thenReturn(RestoreResult.RESTORED);
        when(reservations.findExpiredConfirmedIds(t0, 2)).thenReturn(List.of("bad1", "bad2"));
        when(reservations.findExpiredConfirmedIds(t1, 4)).thenReturn(List.of("bad1", "bad2", "good"));
        when(reservations.findExpiredConfirmedIds(afterBackoff, 2)).thenReturn(List.of("bad1", "bad2"));

        // 1주기: 배치 2건이 모두 실패 → 둘 다 보류
        assertThat(small.runOnce(t0)).isEqualTo(new ExpiryScheduler.ExpiryRunResult(2, 0, 0, 2, 2));
        // 2주기: 보류 수만큼 더 읽어 bad1·bad2 를 건너뛰고 뒤의 good 을 복구
        assertThat(small.runOnce(t1)).isEqualTo(new ExpiryScheduler.ExpiryRunResult(1, 1, 0, 0, 2));
        verify(restore).restore("good", RestoreReason.EXPIRED);
        // 보류 기간(5분)이 지나면 다시 시도
        assertThat(small.runOnce(afterBackoff)).isEqualTo(new ExpiryScheduler.ExpiryRunResult(2, 0, 0, 2, 2));
        verify(restore, times(2)).restore("bad1", RestoreReason.EXPIRED);
    }

    @Test
    void 쓰기_충돌로_실패한_예매는_보류하지_않고_다음_주기에_바로_다시_시도한다() {
        Instant t0 = Instant.parse("2026-12-04T00:00:00Z");
        Instant t1 = t0.plusSeconds(60);
        when(reservations.findExpiredConfirmedIds(any(), anyInt())).thenReturn(List.of("busy"));
        when(restore.restore("busy", RestoreReason.EXPIRED))
                .thenThrow(new RetryableStockException("충돌", null))
                .thenReturn(RestoreResult.RESTORED);

        assertThat(scheduler.runOnce(t0).deferred()).isZero();
        assertThat(scheduler.runOnce(t1).restored()).isEqualTo(1);
    }

    @Test
    void 찾는_단계가_실패해도_주기_실행은_예외를_내보내지_않는다() {
        when(reservations.findExpiredConfirmedIds(any(), anyInt())).thenThrow(new RuntimeException("DynamoDB 장애"));

        scheduler.scheduledRun(); // 예외가 나가면 이 테스트가 실패
    }

    @Test
    void 대상이_없으면_아무것도_하지_않는다() {
        when(reservations.findExpiredConfirmedIds(any(), anyInt())).thenReturn(List.of());

        assertThat(scheduler.runOnce(Instant.now())).isEqualTo(new ExpiryScheduler.ExpiryRunResult(0, 0, 0, 0, 0));
    }

    @Test
    void 배치_크기는_1_이상이고_보류_시간은_0보다_커야_한다() {
        assertThatThrownBy(() -> new ExpiryScheduler(reservations, restore, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ExpiryScheduler(reservations, restore, 10, Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
