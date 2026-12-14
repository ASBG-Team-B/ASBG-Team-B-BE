package com.ticketing.common.exception;

import com.ticketing.stock.RetryableStockException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class GlobalExceptionHandlerTest {

    private MockMvc mockMvc;

    @RestController
    static class ThrowingController {
        @GetMapping("/test/retryable")
        void retryable() {
            throw new RetryableStockException("write conflict", new RuntimeException("cause"));
        }

        @GetMapping("/test/unknown")
        void unknown() {
            throw new IllegalStateException("boom");
        }
    }

    @BeforeEach
    void setUp() {
        MDC.put("requestId", "test-request-id");
        mockMvc = MockMvcBuilders
                .standaloneSetup(new ThrowingController())
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @AfterEach
    void tearDown() {
        MDC.clear();
    }

    @Test
    void retryableStockException_returns503_withRetryAfter() throws Exception {
        mockMvc.perform(get("/test/retryable"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().string("Retry-After", "1"))
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error.code").value("STOCK_UNAVAILABLE"))
                .andExpect(jsonPath("$.requestId").value("test-request-id"));
    }

    @Test
    void unknownException_stillReturns500() throws Exception {
        mockMvc.perform(get("/test/unknown"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.error.code").value("INTERNAL_ERROR"));
    }
}