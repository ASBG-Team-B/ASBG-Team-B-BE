package com.ticketing.messaging.sqs;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "ticketing.sqs")
public record SqsProperties(
    String reservationQueueUrl,
    String reservationDlqUrl,
    int waitTimeSeconds,
    int maxNumberOfMessages
) {
    public SqsProperties {
        if (waitTimeSeconds <= 0) waitTimeSeconds = 20;
        if (maxNumberOfMessages <= 0) maxNumberOfMessages = 1;
    }

    public boolean hasReservationQueue() {
        return reservationQueueUrl != null && !reservationQueueUrl.isBlank();
    }

    public boolean hasReservationDlq() {
        return reservationDlqUrl != null && !reservationDlqUrl.isBlank();
    }
}
