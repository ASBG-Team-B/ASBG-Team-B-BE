package com.ticketing.stock.admin;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.ticketing.common.exception.BusinessException;
import com.ticketing.common.exception.ErrorCode;
import com.ticketing.common.response.ApiResponse;
import com.ticketing.common.security.AdminGuard;
import com.ticketing.infra.dynamo.TicketingProperties;
import com.ticketing.stock.StockAlreadyRegisteredException;
import com.ticketing.stock.StockInfo;
import com.ticketing.stock.StockInventoryService;
import com.ticketing.stock.metrics.StockMetricTrace;
import com.ticketing.stock.metrics.StockMetrics;

import jakarta.validation.Valid;

/**
 * 관리자용 재고 등록·조회 API (k6 부하 테스트 전에 티켓 재고를 넣는 용도).
 *
 * <pre>
 * POST /api/admin/stocks                {"ticketItemId":"T100","totalQuantity":100,"shardCount":4}
 *   201 등록됨 / 400 값 오류 / 403 관리자 아님 / 409 이미 등록된 티켓
 * GET  /api/admin/stocks/{ticketItemId}[?snapshot=true]
 *   200 등록 정보 + 실제 잔여 재고 / 403 관리자 아님 / 404 등록 안 됨 / 503 (snapshot=true 인데 쓰기와 계속 겹침)
 * </pre>
 *
 * 권한은 다른 관리자 API(예매 수동 변경, DLQ)와 같이 {@link AdminGuard}(X-User-Role: ADMIN)로 확인합니다.
 * 재고는 DynamoDB 에만 있으므로 ticketing.storage=dynamodb 일 때만 생깁니다.
 */
@RestController
@RequestMapping("/api/admin/stocks")
@ConditionalOnProperty(name = "ticketing.storage", havingValue = TicketingProperties.DYNAMODB)
public class StockAdminController {

    private final StockInventoryService inventory;
    private final StockMetrics metrics;

    public StockAdminController(StockInventoryService inventory, StockMetrics metrics) {
        this.inventory = inventory;
        this.metrics = metrics;
    }

    @PostMapping
    public ResponseEntity<ApiResponse<StockResponse>> register(
            @RequestHeader(value = "X-User-Role", required = false) String role,
            @Valid @RequestBody StockRegisterRequest req) {
        AdminGuard.requireAdmin(role);
        StockInfo registered;
        StockMetricTrace trace = metrics.startRegister(req.ticketItemId(), req.totalQuantity(), req.shardCountOrDefault());
        try {
            registered = inventory.initialize(req.ticketItemId(), req.totalQuantity(), req.shardCountOrDefault());
        } catch (StockAlreadyRegisteredException e) {
            throw new BusinessException(ErrorCode.CONFLICT, e.getMessage());
        }
        // 대시보드가 순판매량을 총 재고와 비교할 수 있게 등록 정보를 지표 로그로 남김 (성공한 등록만)
        metrics.finish(trace, "REGISTERED");
        // 등록 트랜잭션이 끝난 뒤 DynamoDB 를 다시 읽지 않고 응답을 만듦.
        // 다시 읽다가 실패하면 "등록은 됐는데 500" 이 되고, 재시도는 409 가 되어 결과를 알 수 없게 되므로.
        // 방금 등록했으니 잔여 재고 = 총 재고
        StockResponse body = StockResponse.of(registered, registered.totalQuantity());
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.ok(body));
    }

    /**
     * @param snapshot false(기본): 화면 표시용. 샤드마다 일반 읽기라 판매 중에도 충돌로 실패하지 않지만,
     *                 판매 중에는 한순간의 정확한 값이 아닐 수 있음.
     *                 true: 모든 샤드를 한순간 기준(스냅샷)으로 읽음. k6 teardown 의 "재고 소진" 검증처럼
     *                 정확한 값이 필요할 때 사용. 쓰기와 계속 겹치면 503(Retry-After)이므로 호출하는 쪽이 다시 시도.
     */
    @GetMapping("/{ticketItemId}")
    public ApiResponse<StockResponse> get(
            @RequestHeader(value = "X-User-Role", required = false) String role,
            @PathVariable String ticketItemId,
            @RequestParam(defaultValue = "false") boolean snapshot) {
        AdminGuard.requireAdmin(role);
        return ApiResponse.ok(load(ticketItemId, snapshot));
    }

    private StockResponse load(String ticketItemId, boolean snapshot) {
        StockInfo info = inventory.find(ticketItemId).orElseThrow(() ->
                new BusinessException(ErrorCode.STOCK_NOT_FOUND, "재고가 등록되지 않은 티켓입니다: " + ticketItemId));
        long remaining = snapshot
                ? inventory.sumRemainingFromDb(ticketItemId)       // 한순간 기준 (검증용)
                : inventory.sumRemainingForDisplay(ticketItemId);  // 충돌 없는 일반 읽기 (표시용)
        return StockResponse.of(info, remaining);
    }
}
