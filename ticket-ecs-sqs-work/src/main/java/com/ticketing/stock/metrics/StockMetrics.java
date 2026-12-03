package com.ticketing.stock.metrics;

import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;

/**
 * 부하 테스트(k6)용 재고 지표 로그. 재고 차감·복구 한 번마다 {@code stock.metrics} 로거로 JSON 한 줄을 남깁니다.
 *
 * <pre>
 * {"metric":"stock_deduct","result":"CONFIRMED","ticketItemId":"T100","quantity":1,"shards":4,"path":"single",
 *  "attempts":2,"retries":1,"conflicts":1,"shardMisses":0,"snapshotReads":0,"latencyMs":12,...}
 * </pre>
 *
 * <p>logback-spring.xml 에서 이 로거만 앞부분(시각·레벨) 없이 메시지만 찍도록 해 두었기 때문에,
 * CloudWatch Logs Insights 가 JSON 필드를 자동으로 인식합니다. 끄려면 {@code logging.level.stock.metrics=OFF}.</p>
 *
 * <p>필드 이름은 스케일링·대시보드 파트(오소원 님)와 맞추는 중이라 바뀔 수 있습니다.</p>
 */
@Component
public class StockMetrics {

    /** logback-spring.xml 의 로거 이름과 같아야 함 */
    public static final String LOGGER_NAME = "stock.metrics";

    public static final String DEDUCT = "stock_deduct";
    public static final String RESTORE = "stock_restore";

    private static final Logger log = LoggerFactory.getLogger(LOGGER_NAME);

    public StockMetricTrace startDeduct(String reservationId, String ticketItemId, int quantity) {
        return new StockMetricTrace(DEDUCT, reservationId, ticketItemId, quantity, System.nanoTime());
    }

    public StockMetricTrace startRestore(String reservationId, String reason) {
        StockMetricTrace t = new StockMetricTrace(RESTORE, reservationId, null, null, System.nanoTime());
        t.reason(reason);
        return t;
    }

    /** 처리 결과와 함께 JSON 한 줄을 남깁니다. 로그 실패가 재고 처리를 막지 않도록 예외는 삼킵니다. */
    public void finish(StockMetricTrace t, String result) {
        if (!log.isInfoEnabled()) {
            return;
        }
        try {
            log.info(toJson(t, result, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t.startNanos)));
        } catch (RuntimeException e) {
            // 지표는 보조 정보라 실패해도 무시
        }
    }

    static String toJson(StockMetricTrace t, String result, long latencyMs) {
        Json j = new Json();
        j.str("metric", t.metric);
        j.str("result", result);
        j.str("reason", t.reason);
        j.str("ticketItemId", t.ticketItemId);
        j.num("quantity", t.quantity);
        j.num("shards", t.shards);
        j.str("path", t.path);
        j.num("attempts", t.attempts);
        j.num("retries", Math.max(0, t.attempts - 1));
        j.num("conflicts", t.conflicts);
        if (DEDUCT.equals(t.metric)) {
            j.num("shardMisses", t.shardMisses);
            j.num("snapshotReads", t.snapshotReads);
        }
        j.num("latencyMs", latencyMs);
        j.str("reservationId", t.reservationId);
        j.str("requestId", MDC.get("requestId"));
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
