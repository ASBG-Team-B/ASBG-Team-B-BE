package com.ticketing.stock.metrics;

import java.time.Instant;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.ticketing.infra.dynamo.Times;

/**
 * 부하 테스트(k6)용 재고 지표 로그. 재고 차감·복구 한 번마다 {@code stock.metrics} 로거로 JSON 한 줄을 남깁니다.
 *
 * <pre>
 * {"metric":"stock_deduct","ts":"2026-12-10T05:00:00.123Z","service":"worker","run_id":"r-20261210-1400",
 *  "result":"CONFIRMED","ticket_item_id":"T100","quantity":1,"shards":4,"path":"single","attempts":2,"retries":1,
 *  "conflicts":1,"shard_misses":0,"snapshot_reads":0,"latency_ms":12,"reservation_id":"..."}
 * </pre>
 *
 * <p>필드 형식은 로그/분석 파트(오소원 님)와 합의한 것입니다 (2026-12-04).</p>
 * <ul>
 *   <li>필드 이름은 snake_case: Glue·Athena 가 열 이름을 소문자로 바꾸므로</li>
 *   <li>{@code ts}: 기록 시각, UTC 밀리초 3자리 고정 ({@link Times})</li>
 *   <li>{@code service}: api / worker. Firehose 로 옮기면 로그 그룹 정보가 사라지므로 로그 안에 직접 남김</li>
 *   <li>{@code run_id}: k6 실행 회차. API 는 {@code X-Run-Id} 헤더, 워커는 SQS 메시지 속성에서 받아
 *       MDC {@value #RUN_ID_MDC_KEY} 에 넣어 주면 여기서 읽음. 없으면 {@code none}</li>
 * </ul>
 *
 * <p>logback-spring.xml 에서 이 로거만 앞부분(시각·레벨) 없이 메시지만 찍도록 해 두었기 때문에,
 * CloudWatch Logs Insights 가 JSON 필드를 자동으로 인식합니다. 끄려면 {@code logging.level.stock.metrics=OFF}.</p>
 *
 * <p>지표는 보조 정보라 기록에 실패해도 예외를 밖으로 던지지 않습니다. 재고 차감·복구 결과는 그대로 반환됩니다.</p>
 */
@Component
public class StockMetrics {

    /** logback-spring.xml 의 로거 이름과 같아야 함 */
    public static final String LOGGER_NAME = "stock.metrics";

    public static final String DEDUCT = "stock_deduct";
    public static final String RESTORE = "stock_restore";
    /** 재고 등록 한 번. quantity = 총 재고, shards = 샤드 수 → 대시보드의 오버셀링 검사(순판매량 ≤ 총 재고) 기준값 */
    public static final String REGISTER = "stock_register";

    /** k6 실행 회차 ID 를 담는 MDC 키. API 필터(X-Run-Id 헤더)와 워커(SQS 메시지 속성 run_id)가 넣음 */
    public static final String RUN_ID_MDC_KEY = "runId";
    /** HTTP 요청마다 RequestIdFilter 가 넣는 MDC 키 */
    public static final String REQUEST_ID_MDC_KEY = "requestId";
    public static final String NO_RUN_ID = "none";

    private static final Logger log = LoggerFactory.getLogger(LOGGER_NAME);

    /** 설정값(ticketing.metrics.service). 비어 있으면 HTTP 요청 안이면 api, 아니면 worker 로 판단 */
    private final String configuredService;

    public StockMetrics() {
        this("");
    }

    @Autowired
    public StockMetrics(@Value("${ticketing.metrics.service:}") String configuredService) {
        this.configuredService = configuredService == null ? "" : configuredService.trim();
    }

    public StockMetricTrace startDeduct(String reservationId, String ticketItemId, int quantity) {
        return new StockMetricTrace(DEDUCT, reservationId, ticketItemId, quantity, System.nanoTime());
    }

    /**
     * 재고 등록. 예매 ID 가 없어 reservation_id 는 생략됩니다. 등록이 성공했을 때만 {@code REGISTERED}로 남깁니다.
     * 기존 열(ticket_item_id, quantity, shards)만 쓰므로 로그 테이블(app_metrics) 스키마를 바꾸지 않아도 됩니다.
     */
    public StockMetricTrace startRegister(String ticketItemId, int totalQuantity, int shardCount) {
        StockMetricTrace t = new StockMetricTrace(REGISTER, null, ticketItemId, totalQuantity, System.nanoTime());
        t.shards(shardCount);
        t.attempt();
        return t;
    }

    public StockMetricTrace startRestore(String reservationId, String reason) {
        StockMetricTrace t = new StockMetricTrace(RESTORE, reservationId, null, null, System.nanoTime());
        t.reason(reason);
        return t;
    }

    /**
     * 처리 결과와 함께 JSON 한 줄을 남깁니다.
     * 로그 실패가 재고 처리를 막지 않도록, 값 계산·JSON 만들기·기록 중 어떤 예외도 밖으로 던지지 않습니다
     * (차감·복구는 이미 끝난 뒤라, 여기서 예외가 나가면 호출 쪽이 성공을 실패로 오해할 수 있음).
     */
    public void finish(StockMetricTrace t, String result) {
        try {
            if (!log.isInfoEnabled()) {
                return;
            }
            long latencyMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t.startNanos);
            String requestId = MDC.get(REQUEST_ID_MDC_KEY);
            write(toJson(t, result, latencyMs, Times.format(Instant.now()), service(requestId),
                    runId(MDC.get(RUN_ID_MDC_KEY)), requestId));
        } catch (RuntimeException e) {
            // 지표는 보조 정보라 실패해도 무시
        }
    }

    /** 실제 기록. 테스트에서 기록 실패를 흉내 낼 수 있게 분리 */
    void write(String json) {
        log.info(json);
    }

    /** 설정값이 있으면 그대로, 없으면 HTTP 요청 안(requestId 있음)이면 api, 아니면 worker */
    String service(String requestId) {
        if (!configuredService.isEmpty()) {
            return configuredService;
        }
        return requestId != null ? "api" : "worker";
    }

    static String runId(String fromMdc) {
        return fromMdc == null || fromMdc.isBlank() ? NO_RUN_ID : fromMdc;
    }

    static String toJson(StockMetricTrace t, String result, long latencyMs, String ts, String service,
                         String runId, String requestId) {
        Json j = new Json();
        j.str("metric", t.metric);
        j.str("ts", ts);
        j.str("service", service);
        j.str("run_id", runId);
        j.str("result", result);
        j.str("reason", t.reason);
        j.str("ticket_item_id", t.ticketItemId);
        j.num("quantity", t.quantity);
        j.num("shards", t.shards);
        j.str("path", t.path);
        j.num("attempts", t.attempts);
        j.num("retries", Math.max(0, t.attempts - 1));
        j.num("conflicts", t.conflicts);
        if (DEDUCT.equals(t.metric)) {
            j.num("shard_misses", t.shardMisses);
            j.num("snapshot_reads", t.snapshotReads);
        }
        j.num("latency_ms", latencyMs);
        j.str("reservation_id", t.reservationId);
        j.str("request_id", requestId);
        return j.close();
    }

    /** 의존성 없이 쓰는 작은 JSON 작성기. null 값은 필드를 생략합니다. */
    private static final class Json {
        private final StringBuilder sb = new StringBuilder(256).append('{');
        private boolean first = true;

        void str(String key, String value) {
            if (value == null) {
                return;
            }
            key(key);
            sb.append('"');
            escape(value);
            sb.append('"');
        }

        void num(String key, Number value) {
            if (value == null) {
                return;
            }
            key(key);
            sb.append(value);
        }

        String close() {
            return sb.append('}').toString();
        }

        private void key(String key) {
            if (!first) {
                sb.append(',');
            }
            first = false;
            sb.append('"').append(key).append("\":");
        }

        private void escape(String s) {
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                switch (c) {
                    case '"' -> sb.append("\\\"");
                    case '\\' -> sb.append("\\\\");
                    case '\n' -> sb.append("\\n");
                    case '\r' -> sb.append("\\r");
                    case '\t' -> sb.append("\\t");
                    default -> {
                        if (c < 0x20) {
                            sb.append(String.format("\\u%04x", (int) c));
                        } else {
                            sb.append(c);
                        }
                    }
                }
            }
        }
    }
}
