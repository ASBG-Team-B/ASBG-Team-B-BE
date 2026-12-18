package com.ticketing.stock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;

import com.ticketing.common.exception.BusinessException;
import com.ticketing.stock.admin.StockAdminController;
import com.ticketing.stock.admin.StockRegisterRequest;
import com.ticketing.stock.cache.StockCache;
import com.ticketing.stock.metrics.StockMetrics;
import com.ticketing.stock.restore.RestoreReason;
import com.ticketing.stock.restore.RestoreResult;
import com.ticketing.stock.restore.StockRestoreService;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.CancellationReason;
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException;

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
    @Autowired
    StockCache cache;
    @Autowired
    StockMetrics metrics;
    @Autowired
    StockAdminController admin;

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

    @Test
    void 처리량_제한으로_취소되면_재시도는_하지만_충돌로_세지_않는다() {
        String ticket = newTicketId();
        inventory.initialize(ticket, 5, 1);
        String rid = pending(ticket, 1);
        // 샤드 1개: [0] 차감 기록 [1] 샤드 [2] 예매
        DynamoStockService service = new DynamoStockService(
                failFirstWrite("None", "ProvisionedThroughputExceeded", "None"),
                inventory, reservations, cache, props, metrics);

        assertThat(service.deduct(rid, ticket, 1, paymentDeadline())).isEqualTo(DeductResult.CONFIRMED);

        assertThat(onlyLineFor(rid)).contains("\"attempts\":2", "\"retries\":1", "\"conflicts\":0");
    }

    @Test
    void 실제_TransactionConflict로_취소되면_충돌로_센다() {
        String ticket = newTicketId();
        inventory.initialize(ticket, 5, 1);
        String rid = pending(ticket, 1);
        DynamoStockService service = new DynamoStockService(
                failFirstWrite("None", "TransactionConflict", "None"),
                inventory, reservations, cache, props, metrics);

        assertThat(service.deduct(rid, ticket, 1, paymentDeadline())).isEqualTo(DeductResult.CONFIRMED);

        assertThat(onlyLineFor(rid)).contains("\"attempts\":2", "\"retries\":1", "\"conflicts\":1");
    }

    @Test
    void 복구도_처리량_제한은_충돌로_세지_않고_실제_충돌만_센다() {
        String ticket = newTicketId();
        inventory.initialize(ticket, 5, 1);
        String throttled = pending(ticket, 1);
        String conflicted = pending(ticket, 1);
        stockService.deduct(throttled, ticket, 1, paymentDeadline());
        stockService.deduct(conflicted, ticket, 1, paymentDeadline());
        // 샤드 1개: [0] 예매 [1] 차감 기록 [2] 복구 이력 [3] 샤드
        StockRestoreService throttledRestore = new StockRestoreService(
                failFirstWrite("None", "None", "None", "ThrottlingError"), reservations, cache, props, metrics);
        StockRestoreService conflictedRestore = new StockRestoreService(
                failFirstWrite("None", "None", "None", "TransactionConflict"), reservations, cache, props, metrics);

        assertThat(throttledRestore.restore(throttled, RestoreReason.PAYMENT_FAILED)).isEqualTo(RestoreResult.RESTORED);
        assertThat(conflictedRestore.restore(conflicted, RestoreReason.PAYMENT_FAILED))
                .isEqualTo(RestoreResult.RESTORED);

        assertThat(restoreLineFor(throttled)).contains("\"attempts\":2", "\"conflicts\":0");
        assertThat(restoreLineFor(conflicted)).contains("\"attempts\":2", "\"conflicts\":1");
    }

    @Test
    void 재고를_등록하면_총_재고와_샤드_수가_stock_register로_남고_재등록_실패는_남지_않는다() {
        String ticket = newTicketId();

        admin.register("ADMIN", new StockRegisterRequest(ticket, 2000, 4));
        assertThatThrownBy(() -> admin.register("ADMIN", new StockRegisterRequest(ticket, 10, 1)))
                .isInstanceOf(BusinessException.class); // 409

        List<String> lines = captured.list.stream()
                .map(ILoggingEvent::getFormattedMessage)
                .filter(m -> m.contains("\"metric\":\"stock_register\"") && m.contains("\"" + ticket + "\""))
                .toList();
        assertThat(lines).hasSize(1);
        assertThat(lines.get(0)).startsWith("{\"metric\":\"stock_register\",\"ts\":\"")
                .contains("\"result\":\"REGISTERED\"", "\"ticket_item_id\":\"" + ticket + "\"",
                        "\"quantity\":2000", "\"shards\":4", "\"latency_ms\":")
                .doesNotContain("reservation_id", "shard_misses");
    }

    /** 첫 transactWriteItems 만 주어진 취소 사유로 실패시키고, 나머지 호출은 진짜 DynamoDB Local 로 보내는 클라이언트 */
    private DynamoDbClient failFirstWrite(String... reasonCodes) {
        AtomicBoolean failed = new AtomicBoolean();
        return (DynamoDbClient) Proxy.newProxyInstance(
                DynamoDbClient.class.getClassLoader(),
                new Class<?>[] {DynamoDbClient.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("transactWriteItems") && failed.compareAndSet(false, true)) {
                        throw TransactionCanceledException.builder()
                                .message("테스트용 취소")
                                .cancellationReasons(Arrays.stream(reasonCodes)
                                        .map(code -> CancellationReason.builder().code(code).build())
                                        .toList())
                                .build();
                    }
                    try {
                        return method.invoke(dynamo, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    private String restoreLineFor(String reservationId) {
        return linesFor(reservationId).stream().filter(l -> l.contains("stock_restore")).findFirst().orElseThrow();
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
