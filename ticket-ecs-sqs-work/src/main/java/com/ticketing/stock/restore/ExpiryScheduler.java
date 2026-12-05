package com.ticketing.stock.restore;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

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
 *   <li>그 밖의 오류(차감 기록 손상, 샤드 없음 등)로 실패한 건은 {@code failure-backoff}(기본 5분) 동안 보류.
 *       기한이 가장 오래된 순으로 찾기 때문에, 계속 실패하는 건이 맨 앞을 차지해 뒤의 예매가 영영 처리되지 않는 일을 막음</li>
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

    /** 보류 중인 예매를 건너뛰려고 더 읽는 최대 건수 (보류가 이보다 많으면 경고 로그) */
    static final int MAX_DEFERRED_LOOKAHEAD = 1000;

    private final DynamoReservationRepository reservations;
    private final StockRestoreService restore;
    private final int batchSize;
    private final Duration failureBackoff;
    /** 계속 실패하는 예매 → 다시 시도할 시각. 주기 실행은 한 스레드라 동시 접근은 없지만 테스트 대비 */
    private final Map<String, Instant> deferredUntil = new ConcurrentHashMap<>();

    public ExpiryScheduler(DynamoReservationRepository reservations, StockRestoreService restore, int batchSize) {
        this(reservations, restore, batchSize, Duration.ofMinutes(5));
    }

    @Autowired
    public ExpiryScheduler(DynamoReservationRepository reservations, StockRestoreService restore,
                           @Value("${ticketing.expiry.batch-size:100}") int batchSize,
                           @Value("${ticketing.expiry.failure-backoff:PT5M}") Duration failureBackoff) {
        if (batchSize < 1) {
            throw new IllegalArgumentException("ticketing.expiry.batch-size는 1 이상이어야 합니다: " + batchSize);
        }
        if (failureBackoff.isNegative() || failureBackoff.isZero()) {
            throw new IllegalArgumentException("ticketing.expiry.failure-backoff는 0보다 커야 합니다: " + failureBackoff);
        }
        this.reservations = reservations;
        this.restore = restore;
        this.batchSize = batchSize;
        this.failureBackoff = failureBackoff;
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
        // 보류 기간이 끝난 예매는 다시 시도 대상으로
        deferredUntil.values().removeIf(until -> !until.isAfter(now));

        // 보류 중인 예매가 맨 앞을 차지해도 그 뒤의 예매까지 닿도록, 보류 수만큼 더 읽고 걸러냄
        int extra = Math.min(deferredUntil.size(), MAX_DEFERRED_LOOKAHEAD);
        List<String> ids = reservations.findExpiredConfirmedIds(now, batchSize + extra).stream()
                .filter(id -> !deferredUntil.containsKey(id))
                .limit(batchSize)
                .toList();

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
                failed++; // 쓰기 충돌은 경합이 줄면 풀림 → 보류하지 않고 다음 주기에 바로 다시 시도
            } catch (RuntimeException e) {
                failed++;
                // 데이터 문제(차감 기록 손상, 샤드 없음 등)는 계속 실패할 수 있음 → 잠시 보류해 뒤의 예매를 막지 않게
                deferredUntil.put(id, now.plus(failureBackoff));
                log.warn("만료 처리 실패, {} 동안 보류: reservationId={}, cause={}", failureBackoff, id, e.toString());
            }
        }
        if (deferredUntil.size() > MAX_DEFERRED_LOOKAHEAD) {
            log.warn("만료 처리 보류 중인 예매가 {}건으로 많습니다. 차감 기록·재고 샤드를 확인해 주세요", deferredUntil.size());
        }
        ExpiryRunResult summary = new ExpiryRunResult(ids.size(), restored, skipped, failed, deferredUntil.size());
        if (summary.found() > 0 || summary.deferred() > 0) {
            log.info("만료 점검: 찾음={}, 복구={}, 건너뜀={}, 실패={}, 보류 중={}",
                    summary.found(), summary.restored(), summary.skipped(), summary.failed(), summary.deferred());
        }
        return summary;
    }

    /** 한 번 점검한 결과. deferred = 계속 실패해 잠시 보류 중인 예매 수 (이 워커 기준) */
    public record ExpiryRunResult(int found, int restored, int skipped, int failed, int deferred) {
    }
}
