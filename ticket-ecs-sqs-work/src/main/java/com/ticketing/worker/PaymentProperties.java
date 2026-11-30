package com.ticketing.worker;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "reservation.payment")
public record PaymentProperties(Duration timeout) {
    public PaymentProperties {
        if (timeout == null) timeout = Duration.ofMinutes(10);
    }
}