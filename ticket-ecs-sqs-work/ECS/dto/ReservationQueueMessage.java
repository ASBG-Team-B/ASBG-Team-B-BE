package ecs.sqs.dto;

public class ReservationQueueMessage {

    private String reservationId;
    private String ticketItemId;
    private String userId;
    private int quantity;
    private String requestedAt;

    public ReservationQueueMessage() {
    }

    public ReservationQueueMessage(
            String reservationId,
            String ticketItemId,
            String userId,
            int quantity,
            String requestedAt
    ) {
        this.reservationId = reservationId;
        this.ticketItemId = ticketItemId;
        this.userId = userId;
        this.quantity = quantity;
        this.requestedAt = requestedAt;
    }

    public String getReservationId() {
        return reservationId;
    }

    public String getTicketItemId() {
        return ticketItemId;
    }

    public String getUserId() {
        return userId;
    }

    public int getQuantity() {
        return quantity;
    }

    public String getRequestedAt() {
        return requestedAt;
    }
}