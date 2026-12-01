package com.ticketing.stock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.ticketing.common.exception.GlobalExceptionHandler;
import com.ticketing.stock.admin.StockAdminController;

/** 재고 등록·조회 API (POST/GET /api/admin/stocks) */
class StockAdminControllerTest extends DynamoTestBase {

    @Autowired
    StockAdminController controller;
    @Autowired
    StockInventoryService inventory;
    @Autowired
    StockService stockService;

    /** 다른 관리자 API 와 같은 권한 헤더 (AdminGuard) */
    private static final String ROLE = "X-User-Role";

    MockMvc mvc;

    @BeforeEach
    void setUpMvc() {
        mvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    void 재고를_등록하면_201과_샤드별로_나뉜_재고가_생긴다() throws Exception {
        String ticket = newTicketId();

        register(ticket, 10, 4)
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.ticketItemId").value(ticket))
                .andExpect(jsonPath("$.data.totalQuantity").value(10))
                .andExpect(jsonPath("$.data.shardCount").value(4))
                .andExpect(jsonPath("$.data.remaining").value(10));

        // 10 / 4 → [4, 2, 2, 2] (나머지는 0번 샤드)
        assertThat(shardRemaining(ticket + "#0")).isEqualTo(4);
        assertThat(shardRemaining(ticket + "#3")).isEqualTo(2);
        assertThat(inventory.isRegistered(ticket)).isTrue();
    }

    @Test
    void 샤드_수를_안_주면_1개로_등록된다() throws Exception {
        String ticket = newTicketId();
        mvc.perform(post("/api/admin/stocks").header(ROLE, "ADMIN").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"ticketItemId\":\"" + ticket + "\",\"totalQuantity\":5}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.shardCount").value(1));
    }

    @Test
    void 등록한_티켓은_예매가_되고_조회하면_실제_잔여_재고가_보인다() throws Exception {
        String ticket = newTicketId();
        register(ticket, 3, 2).andExpect(status().isCreated());

        assertThat(stockService.deduct(pending(ticket, 2), ticket, 2, paymentDeadline()))
                .isEqualTo(DeductResult.CONFIRMED);

        mvc.perform(get("/api/admin/stocks/{id}", ticket).header(ROLE, "ADMIN"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalQuantity").value(3))
                .andExpect(jsonPath("$.data.remaining").value(1))
                .andExpect(jsonPath("$.data.registeredAt").isNotEmpty());
    }

    @Test
    void 이미_등록된_티켓을_다시_등록하면_409이고_팔린_재고는_그대로다() throws Exception {
        String ticket = newTicketId();
        register(ticket, 2, 1).andExpect(status().isCreated());
        stockService.deduct(pending(ticket, 1), ticket, 1, paymentDeadline());

        register(ticket, 100, 4)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error.code").value("CONFLICT"));

        assertThat(inventory.sumRemainingFromDb(ticket)).isEqualTo(1); // 덮어써지지 않음
        assertThat(inventory.shardCount(ticket)).isEqualTo(1);
    }

    @Test
    void 등록_안_된_티켓을_조회하면_404() throws Exception {
        String ticket = newTicketId();
        mvc.perform(get("/api/admin/stocks/{id}", ticket).header(ROLE, "ADMIN"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("STOCK_NOT_FOUND"));
        assertThat(inventory.isRegistered(ticket)).isFalse();
    }

    @Test
    void 잘못된_값은_400이고_아무것도_저장되지_않는다() throws Exception {
        String ticket = newTicketId();
        register(ticket, 10, 0).andExpect(status().isBadRequest());   // 샤드 0개
        register(ticket, 10, 100).andExpect(status().isBadRequest()); // 샤드 99개 초과
        register(ticket, -1, 1).andExpect(status().isBadRequest());   // 음수 재고
        register(ticket + "#X", 10, 1).andExpect(status().isBadRequest()); // 샤드 키 구분자 '#'
        register(" ", 10, 1)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));

        assertThat(inventory.isRegistered(ticket)).isFalse();
    }

    @Test
    void 총_재고를_빠뜨리면_400이고_재고_0장으로_등록되지_않는다() throws Exception {
        String ticket = newTicketId();
        mvc.perform(post("/api/admin/stocks").header(ROLE, "ADMIN").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"ticketItemId\":\"" + ticket + "\",\"shardCount\":2}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));

        assertThat(inventory.isRegistered(ticket)).isFalse();
        // 막히지 않았으니 이후 제대로 등록할 수 있음
        register(ticket, 10, 2).andExpect(status().isCreated());
    }

    @Test
    void 총_재고_0을_직접_주면_매진_상태로_등록된다() throws Exception {
        String ticket = newTicketId();
        register(ticket, 0, 1)
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.totalQuantity").value(0))
                .andExpect(jsonPath("$.data.remaining").value(0));
    }

    @Test
    void 등록_응답은_DynamoDB를_다시_읽지_않고_등록_결과로_만든다() {
        String ticket = newTicketId();
        StockInfo info = inventory.initialize(ticket, 7, 3);

        assertThat(info.ticketItemId()).isEqualTo(ticket);
        assertThat(info.totalQuantity()).isEqualTo(7);
        assertThat(info.shardCount()).isEqualTo(3);
        // 돌려준 값이 실제로 저장된 META 와 같음
        assertThat(inventory.find(ticket)).contains(info);
    }

    @Test
    void 관리자가_아니면_403이고_등록되지_않는다() throws Exception {
        String ticket = newTicketId();
        String body = "{\"ticketItemId\":\"" + ticket + "\",\"totalQuantity\":10,\"shardCount\":1}";

        mvc.perform(post("/api/admin/stocks").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("FORBIDDEN"));
        mvc.perform(post("/api/admin/stocks").header(ROLE, "SERVICE")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isForbidden());
        assertThat(inventory.isRegistered(ticket)).isFalse();

        register(ticket, 10, 1).andExpect(status().isCreated());
        mvc.perform(get("/api/admin/stocks/{id}", ticket).header(ROLE, "USER"))
                .andExpect(status().isForbidden());
    }

    private ResultActions register(String ticket, int total, int shards) throws Exception {
        return mvc.perform(post("/api/admin/stocks").header(ROLE, "ADMIN").contentType(MediaType.APPLICATION_JSON)
                .content("{\"ticketItemId\":\"" + ticket + "\",\"totalQuantity\":" + total
                        + ",\"shardCount\":" + shards + "}"));
    }
}
