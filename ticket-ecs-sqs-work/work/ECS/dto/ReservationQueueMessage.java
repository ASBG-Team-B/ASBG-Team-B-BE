package ECS.api.dto;

public class ReservationCreateRequest {

    private String reservationId;
    private String ticketItemId;
    private String userId;
    private int quantity;
    private String requestedAt;

    public ReservationCreateRequest() {
    }

    public ReservationCreateRequest(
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

    public void setReservationId(String reservationId) {
        this.reservationId = reservationId;
    }

    public String getTicketItemId() {
        return ticketItemId;
    }

    public void setTicketItemId(String ticketItemId) {
        this.ticketItemId = ticketItemId;
    }

    public String getUserId() {
        return userId;
    }

    public void setUserId(String userId) {
        this.userId = userId;
    }

    public int getQuantity() {
        return quantity;
    }

    public void setQuantity(int quantity) {
        this.quantity = quantity;
    }

    public String getRequestedAt() {
        return requestedAt;
    }

    public void setRequestedAt(String requestedAt) {
        this.requestedAt = requestedAt;
    }
}