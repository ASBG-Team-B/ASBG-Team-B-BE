package com.ticketing.messaging.sqs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.ticketing.dlq.DlqEventRepository;
import com.ticketing.messaging.DeadLetterConsumer;
import com.ticketing.messaging.InMemoryQueuePublisher;
import com.ticketing.messaging.MessageConsumer;
import com.ticketing.messaging.MessagePublisher;
import com.ticketing.reservation.repository.ReservationRepository;
import com.ticketing.worker.DlqIngestService;
import com.ticketing.worker.DlqIngestWorker;
import com.ticketing.worker.ReservationProcessor;
import com.ticketing.worker.ReservationSqsWorker;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import software.amazon.awssdk.services.sqs.SqsClient;
import tools.jackson.databind.json.JsonMapper;

class SqsModeContextTest {

    private static final String DUMMY_QUEUE_URL =
        "https://sqs.ap-northeast-2.amazonaws.com/123456789012/reservation-queue";
    private static final String DUMMY_DLQ_URL =
        "https://sqs.ap-northeast-2.amazonaws.com/123456789012/reservation-dlq";

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
        .withUserConfiguration(
            SqsConfig.class,
            SqsMessagePublisher.class,
            SqsMessageConsumer.class,
            SqsDeadLetterConsumer.class,
            InMemoryQueuePublisher.class,
            ReservationSqsWorker.class,
            DlqIngestWorker.class,
            TestSupportConfig.class
        );

    @Configuration
    @EnableConfigurationProperties(SqsProperties.class)
    static class TestSupportConfig {

        @Bean
        JsonMapper jsonMapper() {
            return JsonMapper.builder().build();
        }

        @Bean
        ReservationProcessor reservationProcessor() {
            return mock(ReservationProcessor.class);
        }

        @Bean
        DlqEventRepository dlqEventRepository() {
            return mock(DlqEventRepository.class);
        }

        @Bean
        ReservationRepository reservationRepository() {
            return mock(ReservationRepository.class);
        }

        @Bean
        DlqIngestService dlqIngestService(DlqEventRepository dlqRepo, ReservationRepository resRepo) {
            return new DlqIngestService(dlqRepo, resRepo);
        }
    }

    @Test
    void memoryModeRegistersOnlyInMemoryPublisherAndWorkers() {
        contextRunner.run(context -> {
            assertThat(context).hasSingleBean(InMemoryQueuePublisher.class);
            assertThat(context).hasSingleBean(MessagePublisher.class);
            assertThat(context).hasSingleBean(MessageConsumer.class);
            assertThat(context).hasSingleBean(DeadLetterConsumer.class);
            assertThat(context).hasSingleBean(ReservationSqsWorker.class);
            assertThat(context).hasSingleBean(DlqIngestWorker.class);

            assertThat(context).doesNotHaveBean(SqsClient.class);
            assertThat(context).doesNotHaveBean(SqsMessagePublisher.class);
            assertThat(context).doesNotHaveBean(SqsMessageConsumer.class);
            assertThat(context).doesNotHaveBean(SqsDeadLetterConsumer.class);
        });
    }

    @Test
    void sqsApiModeRegistersSqsPublisherOnlyWithoutConsumersOrMemoryBeans() {
        contextRunner
            .withPropertyValues(
                "ticketing.sqs.reservation-queue-url=" + DUMMY_QUEUE_URL,
                "ticketing.sqs.reservation-dlq-url=" + DUMMY_DLQ_URL,
                "ticketing.worker.enabled=false"
            )
            .run(context -> {
                assertThat(context).hasSingleBean(SqsClient.class);
                assertThat(context).hasSingleBean(SqsMessagePublisher.class);
                assertThat(context).hasSingleBean(MessagePublisher.class);

                assertThat(context).doesNotHaveBean(InMemoryQueuePublisher.class);
                assertThat(context).doesNotHaveBean(ReservationSqsWorker.class);
                assertThat(context).doesNotHaveBean(DlqIngestWorker.class);
                assertThat(context).doesNotHaveBean(SqsMessageConsumer.class);
                assertThat(context).doesNotHaveBean(SqsDeadLetterConsumer.class);
            });
    }

    @Test
    void sqsWorkerModeRegistersSqsPublisherAndConsumersWithoutMemoryBeans() {
        contextRunner
            .withPropertyValues(
                "ticketing.sqs.reservation-queue-url=" + DUMMY_QUEUE_URL,
                "ticketing.sqs.reservation-dlq-url=" + DUMMY_DLQ_URL,
                "ticketing.worker.enabled=true"
            )
            .run(context -> {
                assertThat(context).hasSingleBean(SqsClient.class);
                assertThat(context).hasSingleBean(SqsMessagePublisher.class);
                assertThat(context).hasSingleBean(SqsMessageConsumer.class);
                assertThat(context).hasSingleBean(SqsDeadLetterConsumer.class);

                assertThat(context).doesNotHaveBean(InMemoryQueuePublisher.class);
                assertThat(context).doesNotHaveBean(ReservationSqsWorker.class);
                assertThat(context).doesNotHaveBean(DlqIngestWorker.class);
            });
    }
}