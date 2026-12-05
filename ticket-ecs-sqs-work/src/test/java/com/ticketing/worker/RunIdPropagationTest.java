package com.ticketing.worker;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import com.ticketing.common.filter.RequestIdFilter;
import com.ticketing.messaging.EventType;
import com.ticketing.messaging.InMemoryQueuePublisher;
import com.ticketing.messaging.QueueEnvelope;
import com.ticketing.messaging.ReservationMessage;
import com.ticketing.stock.metrics.StockMetrics;
import jakarta.servlet.FilterChain;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class RunIdPropagationTest {

    @Test
    void runId가_run1로_전달되고_없으면_none_유지() throws Exception {
        RequestIdFilter filter = new RequestIdFilter();
        InMemoryQueuePublisher queue = new InMemoryQueuePublisher(3);
        AtomicReference<String> workerRunId = new AtomicReference<>();
        AtomicReference<String> workerRequestId = new AtomicReference<>();

        ReservationProcessor processor = mock(ReservationProcessor.class);
        when(processor.process(any())).thenAnswer(inv -> {
            workerRunId.set(MDC.get(StockMetrics.RUN_ID_MDC_KEY));
            workerRequestId.set(MDC.get(StockMetrics.REQUEST_ID_MDC_KEY));
            return true;
        });

        ReservationSqsWorker worker = new ReservationSqsWorker(queue, processor);

        MockHttpServletRequest reqWithRun = new MockHttpServletRequest();
        reqWithRun.addHeader("X-Run-Id", "run-1");

        AtomicReference<String> capturedRunId = new AtomicReference<>();
        FilterChain chain = (request, response) -> capturedRunId.set(MDC.get(StockMetrics.RUN_ID_MDC_KEY));

        filter.doFilter(reqWithRun, new MockHttpServletResponse(), chain);
        assertEquals("run-1", capturedRunId.get());

        ReservationMessage msg = new ReservationMessage(
                "RESERVATION_EVENT", 1, "R-RUN-1#RESERVATION_REQUESTED#1",
                "R-RUN-1", "ITEM-1", List.of(), "U1", 1,
                EventType.RESERVATION_REQUESTED, null, Instant.now(), "trace-run-1", capturedRunId.get());
        queue.publish(msg);

        QueueEnvelope env = queue.receive();
        assertEquals("run-1", env.message().runId());

        worker.handle(env);
        assertEquals("run-1", workerRunId.get());
        assertNull(workerRequestId.get());

        MockHttpServletRequest reqWithoutRun = new MockHttpServletRequest();
        AtomicReference<String> defaultRunId = new AtomicReference<>();
        filter.doFilter(reqWithoutRun, new MockHttpServletResponse(),
                (request, response) -> defaultRunId.set(MDC.get(StockMetrics.RUN_ID_MDC_KEY)));
        assertEquals("none", defaultRunId.get());
    }
}