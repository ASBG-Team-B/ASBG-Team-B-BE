package com.ticketing.stock;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;

import com.ticketing.infra.dynamo.Attr;
import com.ticketing.infra.dynamo.TableDefinitions;
import com.ticketing.infra.dynamo.TicketingProperties;
import com.ticketing.reservation.domain.Reservation;
import com.ticketing.reservation.domain.ReservationStatus;
import com.ticketing.reservation.repository.DynamoReservationRepository;

import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

/**
 * ticketing.storage=dynamodb 로 앱을 띄우고, PC 안의 DynamoDB Local·Redis 에 붙여서 테스트합니다. (AWS 요금 0원)
 */
@SpringBootTest(properties = "ticketing.storage=dynamodb")
@TestPropertySource(locations = "classpath:application-test-logging.properties")
abstract class DynamoTestBase {

    @DynamicPropertySource
    static void localInfra(DynamicPropertyRegistry registry) {
        LocalInfra.start();
        registry.add("ticketing.aws.dynamodb-endpoint", () -> "http://localhost:" + LocalInfra.DYNAMO_PORT);
        registry.add("spring.data.redis.port", () -> LocalInfra.REDIS_PORT);
        registry.add("spring.data.redis.host", () -> "localhost");
    }

    @Autowired
    protected DynamoDbClient dynamo;
    @Autowired
    protected TicketingProperties props;
    @Autowired
    protected StringRedisTemplate redis;
    @Autowired
    protected DynamoReservationRepository reservations;

    @BeforeEach
    void createTables() {
        TableDefinitions.createAll(dynamo, props.tables());
    }

    /**
     * 작업들을 스레드 풀에서 동시에 실행하고 결과를 순서대로 돌려줍니다.
     * 테스트가 실패하거나 시간이 초과돼도 finally 에서 풀을 반드시 멈춰, 남은 작업이 DynamoDB·Redis 를 계속 건드리지 않게 합니다.
     */
    protected static <T> List<T> runConcurrently(List<Callable<T>> tasks, int threads) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<T>> futures = new ArrayList<>();
            for (Callable<T> task : tasks) {
                futures.add(pool.submit(task));
            }
            List<T> results = new ArrayList<>();
            for (Future<T> f : futures) {
                results.add(f.get(2, TimeUnit.MINUTES));
            }
            return results;
        } finally {
            pool.shutdownNow();
            pool.awaitTermination(10, TimeUnit.SECONDS);
        }
    }

    /**
     * RetryableStockException 이면 다시 시도합니다 (실제로는 SQS 가 메시지를 다시 보내 줌).
     * 인터럽트되면(풀이 shutdownNow 되면) 바로 멈추고, 30초가 지나도 끝나지 않으면 실패로 처리합니다.
     */
    protected static <T> T retryUntilDone(Callable<T> call) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (true) {
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedException("테스트가 중단되어 재시도를 멈춥니다");
            }
            if (System.nanoTime() > deadline) {
                throw new AssertionError("30초 안에 처리되지 않았습니다");
            }
            try {
                return call.call();
            } catch (RetryableStockException e) {
                // SQS 재전달을 흉내내 다시 시도
            }
        }
    }

    /** 테스트마다 다른 티켓 ID를 써서 서로 영향이 없게 함 */
    protected static String newTicketId() {
        return "T-" + UUID.randomUUID();
    }

    /** 워커가 넘겨주는 결제 기한 (지금 + 10분) */
    protected static Instant paymentDeadline() {
        return Instant.now().plus(Duration.ofMinutes(10));
    }

    /** 예매 API가 하는 것처럼 PENDING 예매를 저장 */
    protected String pending(String ticket, int quantity) {
        String rid = UUID.randomUUID().toString();
        reservations.insertIfAbsent(new Reservation(rid, "user-" + rid.substring(0, 8), ticket, quantity));
        return rid;
    }

    protected ReservationStatus statusOf(String rid) {
        return reservations.findById(rid).orElseThrow().getStatus();
    }

    protected int shardRemaining(String shardPk) {
        return Integer.parseInt(dynamo.getItem(b -> b.tableName(props.tables().ticketStock())
                .key(Map.of(Attr.PK, AttributeValue.fromS(shardPk)))
                .consistentRead(true)).item().get(Attr.REMAINING).n());
    }
}
