package com.ticketing.stock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.ticketing.common.exception.GlobalExceptionHandler;
import com.ticketing.stock.admin.StockAdminController;
import com.ticketing.stock.cache.StockCache;
import com.ticketing.stock.metrics.StockMetrics;

import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.CancellationReason;
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException;

/**
 * 판매가 몰리는 동안 관리자 재고 조회(GET /api/admin/stocks/{id})가 실패하지 않는지 확인합니다.
 *
 * <p>12/13 팀 부하 테스트에서 관리자 조회가 3번 실패했습니다. 조회가 모든 샤드를 스냅샷(TransactGetItems)으로 읽는데,
 * 워커의 차감 트랜잭션과 계속 겹쳐 충돌(TransactionConflict)로 취소되었기 때문입니다.
 * 여기서는 "스냅샷 읽기가 항상 충돌로 취소되는" DynamoDB 를 흉내 내어 그 상황을 재현합니다.</p>
 */
class AdminStockReadDuringSalesTest extends DynamoTestBase {

    @Autowired
    StockCache cache;
    @Autowired
    StockService stockService;

    @Test
    void 스냅샷_읽기가_계속_충돌해도_관리자_조회는_200과_실제_잔여_재고를_돌려준다() throws Exception {
        String ticket = newTicketId();
        StockInventoryService inventory = new StockInventoryService(snapshotAlwaysConflicts(), cache, props);
        inventory.initialize(ticket, 10, 4);
        stockService.deduct(pending(ticket, 3), ticket, 3, paymentDeadline());

        // 전제: 스냅샷 읽기는 재시도를 다 써서 실패함 (이전 관리자 조회가 쓰던 방식 → API 503)
        assertThatThrownBy(() -> inventory.sumRemainingFromDb(ticket)).isInstanceOf(RetryableStockException.class);

        MockMvc mvc = MockMvcBuilders.standaloneSetup(new StockAdminController(inventory, new StockMetrics()))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
        mvc.perform(get("/api/admin/stocks/{id}", ticket).header("X-User-Role", "ADMIN"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalQuantity").value(10))
                .andExpect(jsonPath("$.data.remaining").value(7));
    }

    @Test
    void snapshot_true면_한순간_기준으로_읽고_쓰기와_계속_겹치면_503이라_k6가_다시_조회한다() throws Exception {
        String ticket = newTicketId();
        StockInventoryService conflicting = new StockInventoryService(snapshotAlwaysConflicts(), cache, props);
        conflicting.initialize(ticket, 5, 2);
        stockService.deduct(pending(ticket, 5), ticket, 5, paymentDeadline()); // 소진

        // 스냅샷이 계속 충돌 → 503 (k6 teardown 은 200 이 아니면 다시 조회)
        standalone(conflicting).perform(get("/api/admin/stocks/{id}", ticket).param("snapshot", "true")
                        .header("X-User-Role", "ADMIN"))
                .andExpect(status().isServiceUnavailable());

        // 쓰기가 멈추면 스냅샷으로 정확히 0
        standalone(new StockInventoryService(dynamo, cache, props))
                .perform(get("/api/admin/stocks/{id}", ticket).param("snapshot", "true").header("X-User-Role", "ADMIN"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.remaining").value(0));
    }

    private static MockMvc standalone(StockInventoryService inventory) {
        return MockMvcBuilders.standaloneSetup(new StockAdminController(inventory, new StockMetrics()))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    void 표시용_합계는_스냅샷_합계와_같다() {
        String ticket = newTicketId();
        StockInventoryService inventory = new StockInventoryService(dynamo, cache, props);
        inventory.initialize(ticket, 11, 3); // [5, 3, 3]
        stockService.deduct(pending(ticket, 2), ticket, 2, paymentDeadline());

        assertThat(inventory.sumRemainingForDisplay(ticket)).isEqualTo(inventory.sumRemainingFromDb(ticket)).isEqualTo(9);
    }

    /**
     * transactGetItems 만 항상 TransactionConflict 로 취소하고, 나머지 호출은 진짜 DynamoDB Local 로 보내는 클라이언트.
     * ECS 태스크 역할 IAM 정책(Infra modules/reservation/iam_stock.tf)에 없는 BatchGetItem·Scan 을 부르면 바로 실패시켜,
     * 로컬에서는 되지만 배포하면 AccessDenied 가 나는 코드를 막습니다. (PR #40 CodeRabbit 지적)
     */
    private DynamoDbClient snapshotAlwaysConflicts() {
        return (DynamoDbClient) Proxy.newProxyInstance(
                DynamoDbClient.class.getClassLoader(),
                new Class<?>[] {DynamoDbClient.class},
                (proxy, method, args) -> {
                    if (method.getName().startsWith("batchGet") || method.getName().startsWith("scan")) {
                        throw new AssertionError("IAM 정책에 없는 DynamoDB 호출: " + method.getName());
                    }
                    if (method.getName().equals("transactGetItems")) {
                        throw TransactionCanceledException.builder()
                                .message("테스트용 충돌")
                                .cancellationReasons(CancellationReason.builder().code("TransactionConflict").build())
                                .build();
                    }
                    try {
                        return method.invoke(dynamo, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }
}
