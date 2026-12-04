package com.ticketing.stock.restore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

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

        assertThat(result).isEqualTo(new ExpiryScheduler.ExpiryRunResult(5, 2, 1, 2));
        verify(restore).restore("r5", RestoreReason.EXPIRED); // 실패 뒤의 건도 처리됨
    }

    @Test
    void 찾는_단계가_실패해도_주기_실행은_예외를_내보내지_않는다() {
        when(reservations.findExpiredConfirmedIds(any(), anyInt())).thenThrow(new RuntimeException("DynamoDB 장애"));

        scheduler.scheduledRun(); // 예외가 나가면 이 테스트가 실패
    }

    @Test
    void 대상이_없으면_아무것도_하지_않는다() {
        when(reservations.findExpiredConfirmedIds(any(), anyInt())).thenReturn(List.of());

        assertThat(scheduler.runOnce(Instant.now())).isEqualTo(new ExpiryScheduler.ExpiryRunResult(0, 0, 0, 0));
    }

    @Test
    void 배치_크기는_1_이상이어야_한다() {
        assertThatThrownBy(() -> new ExpiryScheduler(reservations, restore, 0))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
