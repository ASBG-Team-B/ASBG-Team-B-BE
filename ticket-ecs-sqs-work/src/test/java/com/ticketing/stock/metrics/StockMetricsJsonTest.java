package com.ticketing.stock.metrics;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** 지표 JSON 문자열 만들기 (스프링 없이 빠르게) */
class StockMetricsJsonTest {

    private final StockMetrics metrics = new StockMetrics();

    @Test
    void 티켓_ID에_따옴표나_줄바꿈이_있어도_JSON이_깨지지_않는다() {
        StockMetricTrace t = metrics.startDeduct("R1", "T\"1\\2\nX", 1);

        String json = StockMetrics.toJson(t, "CONFIRMED", 5);

        assertThat(json).contains("\"ticketItemId\":\"T\\\"1\\\\2\\nX\"");
        assertThat(json).doesNotContain("\n");
    }

    @Test
    void 값이_없는_필드는_생략되고_retries는_attempts에서_1을_뺀_값이다() {
        StockMetricTrace t = metrics.startRestore("R1", "EXPIRED");
        t.attempt();
        t.attempt();
        t.conflict();

        String json = StockMetrics.toJson(t, "RESTORED", 3);

        assertThat(json).isEqualTo("{\"metric\":\"stock_restore\",\"result\":\"RESTORED\",\"reason\":\"EXPIRED\","
                + "\"attempts\":2,\"retries\":1,\"conflicts\":1,\"latencyMs\":3,\"reservationId\":\"R1\"}");
    }
}
