package com.ticketing.worker;

@ConfigurationProperties(prefix = "reservation.payment")
public record PaymentProperties(Duration timeout) {
    public PaymentProperties {
        if (timeout == null) timeout = Duration.ofMinutes(10);
    }
}