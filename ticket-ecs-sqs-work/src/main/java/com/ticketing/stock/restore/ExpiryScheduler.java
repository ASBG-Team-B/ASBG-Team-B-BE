package com.ticketing.stock.restore;

import java.time.Instant;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.ticketing.reservation.repository.DynamoReservationRepository;
import com.ticketing.stock.RetryableStockException;

/**
 * 결제 기한이 지난 CONFIRMED 예매를 주기적으로 찾아 만료시키고 재고를 돌려놓습니다 (워커 앱 안 스케줄러).
 * 이벤트만으로는 "결제 기한이 지났다"는 신호가 생기지 않아 타이머가 필요하므로,
 * 추가 AWS 리소스 없이 기존 만료 GSI 와 {@link StockRestoreService#restore} 를 재사용하는 방식으로 먼저 동작을 확보합니다.
 *
 * <ul>
 *   <li>찾기: {@link DynamoReservationRepository#findExpiredConfirmedIds} (GSI {@code status-expires_at-index}),
 *       기한이 오래된 순으로 한 번에 최대 {@code batchSize} 건. 남은 건은 다음 주기에 이어서 처리</li>
 *   <li>만료: {@link StockRestoreService#restore}(EXPIRED). 상태 변경과 재고 복구가 한 트랜잭션이고,
 *       "CONFIRMED 이고 기한이 지났을 때만" 조건이라 그사이 결제된 예매는 만료되지 않음</li>
 *   <li>워커 태스크가 여러 개라 같은 예매를 동시에 찾아도, 복구가 조건부라 재고는 한 번만 돌아옴
 *       (나머지는 ALREADY_RESTORED)</li>
 *   <li>한 건이 실패해도 다음 건은 계속. 쓰기 충돌(RetryableStockException)로 못 한 건은 다음 주기에 다시 잡힘</li>
 * </ul>
 *
 * <p>켜고 끄기: {@code ticketing.expiry.enabled} (기본 false). ECS에서는 워커 태스크에서만 true, API 태스크는 false.
 * 나중에 실제 SQS 가 연결되어 "CONFIRMED 시점에 10분 뒤 확인 메시지를 지연 발행"하는 방식이 붙으면,
 * 이 스케줄러는 메시지 유실을 잡는 보조 점검으로 남깁니다.</p>
 */
@Component
@ExpiryEnabled
public class ExpiryScheduler {

    private static final Logger log = LoggerFactory.getLogger(ExpiryScheduler.class);

    private final DynamoReservationRepository reservations;
    private final StockRestoreService restore;
    private final int batchSize;

    @Autowired
    public ExpiryScheduler(DynamoReservationRepository reservations, StockRestoreService restore,
                           @Value("${ticketing.expiry.batch-size:100}") int batchSize) {
        if (batchSize < 1) {
            throw new IllegalArgumentException("ticketing.expiry.batch-size는 1 이상이어야 합니다: " + batchSize);
        }
        this.reservations = reservations;
        this.restore = restore;
        this.batchSize = batchSize;
    }

    /** 주기 실행. 어떤 예외도 밖으로 내보내지 않아 다음 주기가 계속 돌게 함 */
    @Scheduled(initialDelayString = "${ticketing.expiry.initial-delay:PT30S}",
            fixedDelayString = "${ticketing.expiry.interval:PT1M}")
    public void scheduledRun() {
        try {
            runOnce(Instant.now());
        } catch (RuntimeException e) {
            log.warn("만료 점검 실패, 다음 주기에 다시 시도: cause={}", e.toString());
        }
    }

    /**
     * 한 번 점검합니다. 테스트에서 직접 부를 수 있게 기준 시각을 받습니다.
     *
     * @return 이번 점검에서 찾은 수·복구한 수·건너뛴 수·실패한 수
     */
    public ExpiryRunResult runOnce(Instant now) {
        List<String> ids = reservations.findExpiredConfirmedIds(now, batchSize);
        int restored = 0;
        int skipped = 0;
        int failed = 0;
        for (String id : ids) {
            try {
                RestoreResult result = restore.restore(id, RestoreReason.EXPIRED);
                if (result == RestoreResult.RESTORED) {
                    restored++;
                } else {
                    // ALREADY_RESTORED(다른 워커가 먼저 처리), NOT_RESTORABLE(그사이 결제됨) 등
                    skipped++;
                }
            } catch (RetryableStockException e) {
                failed++; // 쓰기 충돌이 계속됨 → 아직 CONFIRMED 라 다음 주기에 다시 찾음
            } catch (RuntimeException e) {
                failed++;
                log.warn("만료 처리 실패: reservationId={}, cause={}", id, e.toString());
            }
        }
        ExpiryRunResult summary = new ExpiryRunResult(ids.size(), restored, skipped, failed);
        if (summary.found() > 0) {
            log.info("만료 점검: 찾음={}, 복구={}, 건너뜀={}, 실패={}",
                    summary.found(), summary.restored(), summary.skipped(), summary.failed());
        }
        return summary;
    }

    /** 한 번 점검한 결과 */
    public record ExpiryRunResult(int found, int restored, int skipped, int failed) {
    }
}
