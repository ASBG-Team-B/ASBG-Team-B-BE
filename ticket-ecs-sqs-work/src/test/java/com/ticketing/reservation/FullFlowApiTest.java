package com.ticketing.reservation;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.ticketing.common.exception.GlobalExceptionHandler;
import com.ticketing.dlq.DlqController;
import com.ticketing.dlq.DlqEvent;
import com.ticketing.dlq.DlqService;
import com.ticketing.dlq.InMemoryDlqEventRepository;
import com.ticketing.messaging.InMemoryQueuePublisher;
import com.ticketing.reservation.controller.ReservationAdminController;
import com.ticketing.reservation.controller.ReservationLifecycleController;
import com.ticketing.reservation.domain.Reservation;
import com.ticketing.reservation.domain.ReservationStatus;
import com.ticketing.reservation.recovery.InMemoryReservationRecovery;
import com.ticketing.reservation.recovery.ReservationRecoveryController;
import com.ticketing.reservation.recovery.ReservationRecoveryService;
import com.ticketing.reservation.repository.InMemoryReservationRepository;
import com.ticketing.reservation.service.ReservationAdminService;
import com.ticketing.reservation.service.ReservationLifecycleService;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class FullFlowApiTest {

    InMemoryReservationRepository repository = new InMemoryReservationRepository();
    InMemoryDlqEventRepository dlqRepository = new InMemoryDlqEventRepository();
    InMemoryQueuePublisher queue = new InMemoryQueuePublisher(3);
    InMemoryReservationRecovery recovery = new InMemoryReservationRecovery(repository);

    private MockMvc buildMvc() {
        return MockMvcBuilders.standaloneSetup(
                        new DlqController(new DlqService(dlqRepository, repository, queue)),
                        new ReservationAdminController(new ReservationAdminService(repository)),
                        new ReservationLifecycleController(new ReservationLifecycleService(repository, recovery)),
                        new ReservationRecoveryController(new ReservationRecoveryService(repository, recovery)))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    void 결제_취소_만료_복구_PATCH_DLQ_흐름_동작_확인() throws Exception {
        MockMvc mvc = buildMvc();

        repository.insertIfAbsent(new Reservation("R-PAY", "U1", "ITEM-1", 1));
        repository.transitionStatus("R-PAY", ReservationStatus.PENDING, ReservationStatus.CONFIRMED,
                Instant.now().plusSeconds(600), null);

        String paidRes = mvc.perform(post("/api/reservations/R-PAY/pay").header("X-User-Id", "U1"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertTrue(paidRes.contains("PAID"), paidRes);

        repository.insertIfAbsent(new Reservation("R-CANCEL-PENDING", "U1", "ITEM-1", 1));
        String cancelRes = mvc.perform(delete("/api/reservations/R-CANCEL-PENDING").header("X-User-Id", "U1"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertTrue(cancelRes.contains("FAILED"), cancelRes);

        repository.insertIfAbsent(new Reservation("R-EXP", "U1", "ITEM-1", 1));
        repository.transitionStatus("R-EXP", ReservationStatus.PENDING, ReservationStatus.CONFIRMED,
                Instant.now().minusSeconds(5), null);
        String expRes = mvc.perform(post("/api/reservations/R-EXP/expire").header("X-User-Role", "SERVICE"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertTrue(expRes.contains("EXPIRED"), expRes);

        repository.insertIfAbsent(new Reservation("R-PATCH", "U1", "ITEM-1", 1));
        String patchOk = mvc.perform(patch("/api/reservations/R-PATCH")
                        .header("X-User-Role", "ADMIN")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"FAILED\",\"reason\":\"MANUAL_TEST\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertTrue(patchOk.contains("FAILED"), patchOk);

        mvc.perform(patch("/api/reservations/R-PAY")
                        .header("X-User-Role", "ADMIN")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"PAID\"}"))
                .andExpect(status().isConflict());

        repository.insertIfAbsent(new Reservation("R-DLQ", "U1", "ITEM-1", 1));
        repository.transitionStatus("R-DLQ", ReservationStatus.PENDING, ReservationStatus.FAILED,
                null, "WORKER_ERROR");
        DlqEvent ev = dlqRepository.create("R-DLQ", null, "WORKER_ERROR", "boom", 3);

        String listJson = mvc.perform(get("/api/queue/dlq/reservations").header("X-User-Role", "ADMIN"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertTrue(listJson.contains("R-DLQ"), listJson);

        String retryJson = mvc.perform(post("/api/queue/dlq/reservations/" + ev.getDlqId() + "/retry")
                        .header("X-User-Role", "ADMIN"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertTrue(retryJson.contains("REDRIVEN"), retryJson);
        assertEquals(ReservationStatus.PENDING, repository.findById("R-DLQ").orElseThrow().getStatus());
        assertEquals(1, queue.size());

        DlqEvent ev2 = dlqRepository.create("R-DLQ-2", null, "SOLD_OUT", "sold out", 3);
        String delJson = mvc.perform(delete("/api/queue/dlq/reservations/" + ev2.getDlqId())
                        .header("X-User-Role", "ADMIN"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertTrue(delJson.contains("DISCARDED"), delJson);
    }
}