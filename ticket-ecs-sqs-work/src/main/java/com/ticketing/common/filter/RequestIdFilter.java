package com.ticketing.common.filter;

import com.ticketing.stock.metrics.StockMetrics;
import jakarta.servlet.*;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;

@Component
public class RequestIdFilter implements Filter {

    private static final String DEFAULT_RUN_ID = "none";

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        HttpServletRequest httpRequest = (HttpServletRequest) request;

        String requestId = httpRequest.getHeader("X-Request-Id");
        if (requestId == null || requestId.isBlank()) {
            requestId = UUID.randomUUID().toString();
        }

        String runId = httpRequest.getHeader("X-Run-Id");
        if (runId == null || runId.isBlank()) {
            runId = DEFAULT_RUN_ID;
        }

        MDC.put("requestId", requestId);
        MDC.put(StockMetrics.RUN_ID_MDC_KEY, runId);
        try {
            chain.doFilter(request, response);
        } finally {
            MDC.remove(StockMetrics.RUN_ID_MDC_KEY);
            MDC.remove("requestId");
        }
    }
}
