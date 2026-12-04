package com.ticketing.stock;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;

import com.ticketing.stock.metrics.StockMetrics;
import com.ticketing.stock.restore.RestoreReason;
import com.ticketing.stock.restore.StockRestoreService;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/**
 * 재고 차감·복구 한 번마다 stock.metrics 로거로 JSON 한 줄이 남는지 확인합니다 (부하 테스트 지표용).
 * 다른 테스트의 로그와 섞이지 않도록 예매 ID 로 골라서 봅니다.
 */
class StockMetricsLogTest extends DynamoTestBase {

    @Autowired
    StockInventoryService inventory;
    @Autowired
    StockService stockService;
    @Autowired
    StockRestoreService restore;

    private final ListAppender<ILoggingEvent> captured = new ListAppender<>();
    private Logger metricsLogger;

    @BeforeEach
    void captureMetricsLog() {
        metricsLogger = (Logger) LoggerFactory.getLogger(StockMetrics.LOGGER_NAME);
        captured.start();
        metricsLogger.addAppender(captured);
    }

    @AfterEach
    void stopCapture() {
        metricsLogger.detachAppender(captured);
        captured.stop();
    }

    @Test
    void 차감에_성공하면_결과와_샤드_수와_처리_시간이_한_줄로_남는다() {
        String ticket = newTicketId();
        inventory.initialize(ticket, 8, 4);
        String rid = pending(ticket, 1);

        assertThat(stockService.deduct(rid, ticket, 1, paymentDeadline())).isEqualTo(DeductResult.CONFIRMED);

        String line = onlyLineFor(rid);
        assertThat(line).startsWith("{\"metric\":\"stock_deduct\",\"ts\":\"").endsWith("}");
        assertThat(line).containsPattern("\"ts\":\"\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}Z\"");
        // 워커처럼 HTTP 요청 밖에서 불렸고 k6 실행 ID 가 없으면
        assertThat(line).contains("\"service\":\"worker\"", "\"run_id\":\"none\"", "\"result\":\"CONFIRMED\"");
        assertThat(line).doesNotContain("request_id");
        assertThat(line).contains("\"ticket_item_id\":\"" + ticket + "\"", "\"quantity\":1", "\"shards\":4",
                "\"path\":\"single\"", "\"attempts\":1", "\"retries\":0", "\"conflicts\":0", "\"latency_ms\":");
        assertThat(line).doesNotContain("\n");
    }

    @Test
    void 여러_샤드에서_나눠_차감하면_split과_스냅샷_재확인_횟수가_남는다() {
        String ticket = newTicketId();
        inventory.initialize(ticket, 2, 2); // [1, 1]
        String rid = pending(ticket, 2);

        assertThat(stockService.deduct(rid, ticket, 2, paymentDeadline())).isEqualTo(DeductResult.CONFIRMED);

        String line = onlyLineFor(rid);
        assertThat(line).contains("\"result\":\"CONFIRMED\"", "\"path\":\"split\"", "\"shard_misses\":2",
                "\"snapshot_reads\":1", "\"attempts\":3", "\"retries\":2");
    }

    @Test
    void 매진이면_SOLD_OUT과_차감_안_함이_남는다() {
        String ticket = newTicketId();
        inventory.initialize(ticket, 0, 1);
        String rid = pending(ticket, 1);

        assertThat(stockService.deduct(rid, ticket, 1, paymentDeadline())).isEqualTo(DeductResult.SOLD_OUT);

        assertThat(onlyLineFor(rid)).contains("\"result\":\"SOLD_OUT\"", "\"path\":\"none\"");
    }

    @Test
    void 같은_메시지가_두_번_오면_두_번째는_ALREADY_PROCESSED로_남는다() {
        String ticket = newTicketId();
        inventory.initialize(ticket, 5, 1);
        String rid = pending(ticket, 1);

        stockService.deduct(rid, ticket, 1, paymentDeadline());
        stockService.deduct(rid, ticket, 1, paymentDeadline());

        List<String> lines = linesFor(rid);
        assertThat(lines).hasSize(2);
        assertThat(lines.get(0)).contains("\"result\":\"CONFIRMED\"");
        assertThat(lines.get(1)).contains("\"result\":\"ALREADY_PROCESSED\"");
    }

    @Test
    void 복구하면_사유와_수량이_stock_restore로_남는다() {
        String ticket = newTicketId();
        inventory.initialize(ticket, 3, 2);
        String rid = pending(ticket, 2);
        stockService.deduct(rid, ticket, 2, paymentDeadline());

        restore.restore(rid, RestoreReason.PAYMENT_FAILED);

        String line = linesFor(rid).stream().filter(l -> l.contains("stock_restore")).findFirst().orElseThrow();
        assertThat(line).startsWith("{\"metric\":\"stock_restore\",\"ts\":\"");
        assertThat(line).contains("\"result\":\"RESTORED\",\"reason\":\"PAYMENT_FAILED\"");
        assertThat(line).contains("\"ticket_item_id\":\"" + ticket + "\"", "\"quantity\":2", "\"attempts\":1",
                "\"conflicts\":0", "\"latency_ms\":");
        assertThat(line).doesNotContain("shard_misses", "snapshot_reads"); // 차감 전용 필드는 없음
    }

    @Test
    void 차감한_적_없는_예매의_복구는_NOTHING_TO_RESTORE로_남는다() {
        String rid = pending(newTicketId(), 1);

        restore.restore(rid, RestoreReason.EXPIRED);

        String line = onlyLineFor(rid);
        assertThat(line).contains("\"result\":\"NOTHING_TO_RESTORE\"", "\"reason\":\"EXPIRED\"");
        assertThat(line).doesNotContain("ticket_item_id"); // 차감 기록이 없어 알 수 없는 값은 생략
    }

    @Test
    void HTTP_요청_안에서_k6_실행_ID가_있으면_service_api와_run_id가_남는다() {
        String ticket = newTicketId();
        inventory.initialize(ticket, 2, 1);
        String rid = pending(ticket, 1);
        stockService.deduct(rid, ticket, 1, paymentDeadline());

        // API 필터가 넣어 주는 값 흉내 (RequestIdFilter 의 requestId, X-Run-Id 헤더의 runId)
        MDC.put(StockMetrics.REQUEST_ID_MDC_KEY, "req-123");
        MDC.put(StockMetrics.RUN_ID_MDC_KEY, "r-20261210-1400");
        try {
            restore.restore(rid, RestoreReason.PAYMENT_FAILED);
        } finally {
            MDC.clear();
        }

        String line = linesFor(rid).stream().filter(l -> l.contains("stock_restore")).findFirst().orElseThrow();
        assertThat(line).contains("\"service\":\"api\"", "\"run_id\":\"r-20261210-1400\"",
                "\"request_id\":\"req-123\"");
    }

    private List<String> linesFor(String reservationId) {
        return captured.list.stream()
                .map(ILoggingEvent::getFormattedMessage)
                .filter(m -> m.contains("\"reservation_id\":\"" + reservationId + "\""))
                .toList();
    }

    private String onlyLineFor(String reservationId) {
        List<String> lines = linesFor(reservationId);
        assertThat(lines).as("예매 %s 의 지표 로그", reservationId).hasSize(1);
        return lines.get(0);
    }
}
