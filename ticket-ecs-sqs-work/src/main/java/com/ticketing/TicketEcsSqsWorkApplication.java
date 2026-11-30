package com.ticketing;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class TicketEcsSqsWorkApplication {

    public static void main(String[] args) {
        SpringApplication.run(TicketEcsSqsWorkApplication.class, args);
    }
}