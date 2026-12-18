package com.ticketing.stock;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.ServerSocket;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;

import com.ticketing.infra.dynamo.TableDefinitions;
import com.ticketing.infra.dynamo.TicketingProperties;
import com.ticketing.reservation.domain.Reservation;
import com.ticketing.reservation.repository.DynamoReservationRepository;
import com.ticketing.stock.cache.StockCache;
import com.ticketing.stock.restore.RestoreReason;
import com.ticketing.stock.restore.RestoreResult;
import com.ticketing.stock.restore.StockRestoreService;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

/**
 * Redis 를 띄우지 않은 배포(Infra enable_redis = false)처럼 캐시를 끈 경우 (ticketing.stock.cache-enabled=false).
 *
 * <p>12/13 팀 부하 테스트에서는 Redis 를 끈 채로 배포하자 REDIS_HOST 가 없어 앱이 localhost:6379 로 계속 접속을 시도했고,
 * 캐시 호출마다 경고 로그가 남아 워커 로그가 1시간에 약 20만 줄 쌓였습니다.
 * 캐시를 끄면 Redis 를 아예 호출하지 않아 경고가 한 줄도 남지 않고, 예매·매진·복구는 DynamoDB 만으로 그대로 동작해야 합니다.</p>
 *
 * <p>Redis 주소는 아무것도 듣고 있지 않은 포트로 둡니다. 캐시가 Redis 를 한 번이라도 호출하면 경고 로그가 남아 테스트가 실패합니다.</p>
 */
@SpringBootTest(properties = {
        "ticketing.storage=dynamodb",
        "ticketing.stock.cache-enabled=false",
        "spring.data.redis.timeout=500ms",
        "spring.data.redis.connect-timeout=500ms"
})
@TestPropertySource(locations = "classpath:application-test-logging.properties")
class StockCacheDisabledDynamoTest {

    private static final int DEAD_REDIS_PORT = unusedPort();

    @DynamicPropertySource
    static void localInfra(DynamicPropertyRegistry registry) {
        LocalInfra.start();
        registry.add("ticketing.aws.dynamodb-endpoint", () -> "http://localhost:" + LocalInfra.DYNAMO_PORT);
        registry.add("spring.data.redis.host", () -> "localhost");
        registry.add("spring.data.redis.port", () -> DEAD_REDIS_PORT);
    }

    @Autowired
    DynamoDbClient dynamo;
    @Autowired
    TicketingProperties props;
    @Autowired
    DynamoReservationRepository reservations;
    @Autowired
    StockInventoryService inventory;
    @Autowired
    StockService stockService;
    @Autowired
    StockRestoreService restoreService;
    @Autowired
    StockCache cache;

    private final ListAppender<ILoggingEvent> captured = new ListAppender<>();
    private Logger cacheLogger;

    @BeforeEach
    void setUp() {
        TableDefinitions.createAll(dynamo, props.tables());
        cacheLogger = (Logger) LoggerFactory.getLogger(StockCache.class);
        captured.start();
        cacheLogger.addAppender(captured);
    }

    @AfterEach
    void tearDown() {
        cacheLogger.detachAppender(captured);
        captured.stop();
    }

    @Test
    void 캐시를_끄면_Redis를_호출하지_않고_차감_매진_조회_복구가_DynamoDB만으로_된다() {
        assertThat(cache.isEnabled()).isFalse();
        String ticket = "T-" + UUID.randomUUID();
        inventory.initialize(ticket, 1, 1);

        String first = pending(ticket);
        assertThat(stockService.deduct(first, ticket, 1, paymentDeadline())).isEqualTo(DeductResult.CONFIRMED);
        assertThat(stockService.deduct(pending(ticket), ticket, 1, paymentDeadline()))
                .isEqualTo(DeductResult.SOLD_OUT); // 초과 판매 없음
        assertThat(cache.isSoldOut(ticket)).isFalse(); // 플래그가 없으니 API 는 막지 않고 워커(DynamoDB)에게 넘김
        assertThat(inventory.getRemaining(ticket)).isZero(); // 캐시 없이 DynamoDB 합계

        assertThat(restoreService.restore(first, RestoreReason.PAYMENT_FAILED)).isEqualTo(RestoreResult.RESTORED);
        assertThat(inventory.getRemaining(ticket)).isEqualTo(1);

        // Redis 를 한 번이라도 호출했다면 "Redis ... 실패" 경고가 남았을 것
        assertThat(captured.list).noneMatch(e -> e.getLevel().isGreaterOrEqual(Level.WARN));
    }

    private String pending(String ticket) {
        String rid = UUID.randomUUID().toString();
        reservations.insertIfAbsent(new Reservation(rid, "user-" + rid.substring(0, 8), ticket, 1));
        return rid;
    }

    private static Instant paymentDeadline() {
        return Instant.now().plus(Duration.ofMinutes(10));
    }

    private static int unusedPort() {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
