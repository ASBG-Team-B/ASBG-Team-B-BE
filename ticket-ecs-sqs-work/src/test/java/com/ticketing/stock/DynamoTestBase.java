package com.ticketing.stock;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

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
