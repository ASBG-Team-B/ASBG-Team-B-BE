package com.ticketing.stock.metrics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

/** 지표 JSON 문자열 만들기와 기록 실패 처리 (스프링 없이 빠르게) */
class StockMetricsJsonTest {

    private final StockMetrics metrics = new StockMetrics();

    @AfterEach
    void clearMdc() {
        MDC.clear();
    }

    @Test
    void 티켓_ID에_따옴표나_줄바꿈이_있어도_JSON이_깨지지_않는다() {
        StockMetricTrace t = metrics.startDeduct("R1", "T\"1\\2\nX", 1);

        String json = StockMetrics.toJson(t, "CONFIRMED", 5, "2026-12-10T05:00:00.123Z", "worker", "none", null);

        assertThat(json).contains("\"ticket_item_id\":\"T\\\"1\\\\2\\nX\"");
        assertThat(json).doesNotContain("\n");
    }

    @Test
    void 합의한_형식대로_snake_case와_ts_service_run_id가_들어가고_값이_없는_필드는_생략된다() {
        StockMetricTrace t = metrics.startRestore("R1", "EXPIRED");
        t.attempt();
        t.attempt();
        t.conflict();

        String json = StockMetrics.toJson(t, "RESTORED", 3, "2026-12-10T05:00:00.123Z", "api", "r-20261210-1400",
                "req-1");

        assertThat(json).isEqualTo("{\"metric\":\"stock_restore\",\"ts\":\"2026-12-10T05:00:00.123Z\","
                + "\"service\":\"api\",\"run_id\":\"r-20261210-1400\",\"result\":\"RESTORED\",\"reason\":\"EXPIRED\","
                + "\"attempts\":2,\"retries\":1,\"conflicts\":1,\"latency_ms\":3,\"reservation_id\":\"R1\","
                + "\"request_id\":\"req-1\"}");
    }

    @Test
    void service는_설정값이_있으면_그대로_없으면_HTTP_요청_안이면_api_아니면_worker() {
        assertThat(new StockMetrics("worker").service("req-1")).isEqualTo("worker");
        assertThat(new StockMetrics("").service("req-1")).isEqualTo("api");
        assertThat(new StockMetrics("").service(null)).isEqualTo("worker");
    }

    @Test
    void run_id가_없으면_none() {
        assertThat(StockMetrics.runId(null)).isEqualTo("none");
        assertThat(StockMetrics.runId(" ")).isEqualTo("none");
        assertThat(StockMetrics.runId("r-20261210-1400")).isEqualTo("r-20261210-1400");
    }

    @Test
    void 기록에_실패해도_예외를_밖으로_던지지_않는다() {
        StockMetrics failing = new StockMetrics() {
            @Override
            void write(String json) {
                throw new IllegalStateException("로그 기록 실패를 흉내");
            }
        };
        StockMetricTrace t = failing.startDeduct("R1", "T1", 1);

        assertThatCode(() -> failing.finish(t, "CONFIRMED")).doesNotThrowAnyException();
    }

    @Test
    void 값을_만드는_중에_실패해도_예외를_밖으로_던지지_않는다() {
        // 잘못 만들어진 trace(null)여도 차감·복구 결과에 영향을 주지 않아야 함
        assertThatCode(() -> metrics.finish(null, "CONFIRMED")).doesNotThrowAnyException();
    }
}
