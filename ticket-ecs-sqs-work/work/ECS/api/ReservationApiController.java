package ECS.api;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import ECS.api.dto.ReservationCreateRequest;
import SQS.SqsQueueClient;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/reservations")
public class ReservationApiController {

    private final SqsQueueClient sqsQueueClient;
    private final ObjectMapper objectMapper;

    public ReservationApiController(SqsQueueClient sqsQueueClient, ObjectMapper objectMapper) {
        this.sqsQueueClient = sqsQueueClient;
        this.objectMapper = objectMapper;
    }

    @PostMapping
    public ResponseEntity> createReservation(@RequestBody ReservationCreateRequest request) {
        String reservationId = (request.getReservationId() != null && !request.getReservationId().isBlank())
                ? request.getReservationId()
                : "RSV-" + UUID.randomUUID().toString().substring(0, 8);

        String requestedAt = (request.getRequestedAt() != null && !request.getRequestedAt().isBlank())
                ? request.getRequestedAt()
                : Instant.now().toString();

        ReservationCreateRequest payload = new ReservationCreateRequest(
                reservationId,
                request.getTicketItemId(),
                request.getUserId(),
                request.getQuantity(),
                requestedAt
        );

        try {
            String json = objectMapper.writeValueAsString(payload);
            sqsQueueClient.sendReservationMessage(json, request.getTicketItemId());
        } catch (JsonProcessingException e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("accepted", false, "error", "SERIALIZATION_FAILED"));
        }

        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .body(Map.of(
                        "accepted", true,
                        "reservationId", reservationId,
                        "status", "QUEUED"
                ));
    }
}