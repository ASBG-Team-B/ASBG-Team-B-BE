package com.ticketing.reservation;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.ticketing.common.exception.GlobalExceptionHandler;
import com.ticketing.messaging.InMemoryQueuePublisher;
import com.ticketing.messaging.MessagePublisher;
import com.ticketing.reservation.controller.ReservationQueueController;
import com.ticketing.reservation.recovery.ReservationRecoveryController;
import com.ticketing.reservation.recovery.ReservationRecoveryService;
import com.ticketing.reservation.repository.InMemoryReservationRepository;
import com.ticketing.reservation.service.ReservationService;
import com.ticketing.reservation.soldout.SoldOutChecker;
import com.ticketing.stock.restore.RestoreResult;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class ReservationApiTest {

    static final String BODY = "{\"ticketItemId\":\"ITEM-1\",\"seatIds\":[],\"quantity\":2}";

    InMemoryReservationRepository repository = new InMemoryReservationRepository();
    InMemoryQueuePublisher queue = new InMemoryQueuePublisher(3);

    private MockMvc reservationMvc(MessagePublisher publisher, SoldOutChecker checker) {
        ReservationService service = new ReservationService(repository, publisher, checker, itemId -> true);
        return MockMvcBuilders.standaloneSetup(new ReservationQueueController(service))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    private MockMvc recoveryMvc() {
        return MockMvcBuilders.standaloneSetup(
                        new ReservationRecoveryController(new ReservationRecoveryService(
                                repository, (id, reason) -> RestoreResult.RESTORED)))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    private String performPost(MockMvc mvc, String userId, String body, int expectedStatus) throws Exception {
        return mvc.perform(post("/api/queue/reservations")
                        .header("X-User-Id", userId)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().is(expectedStatus))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    @Test
    void 접수하면_202와_reservationId를_반환하고_PENDING으로_조회된다() throws Exception {
        MockMvc mvc = reservationMvc(queue, id -> false);

        String res = performPost(mvc, "U1", BODY, 202);
        Matcher m = Pattern.compile("\"reservationId\"\\s*:\\s*\"([^\"]+)\"").matcher(res);
        assertTrue(m.find(), "reservationId가 응답에 있어야 함: " + res);
        assertEquals(1, queue.size());

        String detail = mvc.perform(get("/api/queue/reservations/" + m.group(1)).header("X-User-Id", "U1"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertTrue(detail.contains("PENDING"), detail);
    }

    @Test
    void 타인이_조회하면_404() throws Exception {
        MockMvc mvc = reservationMvc(queue, id -> false);
        String res = performPost(mvc, "U1", BODY, 202);
        Matcher m = Pattern.compile("\"reservationId\"\\s*:\\s*\"([^\"]+)\"").matcher(res);
        assertTrue(m.find());

        String err = mvc.perform(get("/api/queue/reservations/" + m.group(1)).header("X-User-Id", "U2"))
                .andExpect(status().isNotFound())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertTrue(err.contains("RESERVATION_NOT_FOUND"), err);
    }

    @Test
    void 수량이_0이면_400_VALIDATION_FAILED() throws Exception {
        MockMvc mvc = reservationMvc(queue, id -> false);

        String err = performPost(mvc, "U1", "{\"ticketItemId\":\"ITEM-1\",\"seatIds\":[],\"quantity\":0}", 400);
        assertTrue(err.contains("VALIDATION_FAILED"), err);
        assertEquals(0, queue.size());
    }

    @Test
    void 매진이면_409_CONFLICT이고_큐에_발행하지_않는다() throws Exception {
        MockMvc mvc = reservationMvc(queue, id -> true);

        String err = performPost(mvc, "U1", BODY, 409);
        assertTrue(err.contains("CONFLICT"), err);
        assertEquals(0, queue.size());
    }

    @Test
    void 큐_발행에_실패하면_503_QUEUE_UNAVAILABLE() throws Exception {
        MessagePublisher failing = m -> { throw new RuntimeException("sqs down"); };
        MockMvc mvc = reservationMvc(failing, id -> false);

        String err = performPost(mvc, "U1", BODY, 503);
        assertTrue(err.contains("QUEUE_UNAVAILABLE"), err);
    }

    @Test
    void 만료_API는_SERVICE도_호출할_수_있지만_USER나_역할없음은_403() throws Exception {
        MockMvc mvc = recoveryMvc();
        mvc.perform(post("/api/reservations/NOPE/expire"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/reservations/NOPE/expire").header("X-User-Role", "USER"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/reservations/NOPE/expire").header("X-User-Role", "SERVICE"))
                .andExpect(status().isNotFound());
    }
}