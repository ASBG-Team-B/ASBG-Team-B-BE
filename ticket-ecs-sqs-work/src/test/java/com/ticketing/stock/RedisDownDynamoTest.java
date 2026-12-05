package com.ticketing.stock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.ServerSocket;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;

import com.ticketing.infra.dynamo.TableDefinitions;
import com.ticketing.infra.dynamo.TicketingProperties;
import com.ticketing.reservation.domain.Reservation;
import com.ticketing.reservation.domain.ReservationStatus;
import com.ticketing.reservation.dto.ReservationCreateRequest;
import com.ticketing.reservation.dto.ReservationDetailResponse;
import com.ticketing.reservation.repository.DynamoReservationRepository;
import com.ticketing.reservation.service.ReservationService;
import com.ticketing.stock.restore.RestoreReason;
import com.ticketing.stock.restore.RestoreResult;
import com.ticketing.stock.restore.StockRestoreService;

import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

/**
 * Redis(ElastiCache)가 꺼져 있어도 예매가 계속되는지 확인합니다.
 *
 * DynamoDB Local 은 그대로 쓰고, Redis 주소만 아무것도 듣고 있지 않은 포트로 돌립니다.
 * (Infra README: 테스트가 끝나면 enable_redis = false 로 Redis 를 끄는 상황과 같음)
 *
 * 캐시는 "보여주기"와 "빠른 거절"에만 쓰고 판매 판단은 DynamoDB 조건부 쓰기가 하므로,
 * 접수·차감·매진 판단·잔여 재고 조회·복구가 모두 Redis 없이 동작해야 합니다.
 */
@SpringBootTest(properties = {
        "ticketing.storage=dynamodb",
        // 연결이 거절되면 바로 실패하지만, 혹시 응답이 없을 때 테스트가 오래 멈추지 않게 짧게 둠
        "spring.data.redis.timeout=500ms",
        "spring.data.redis.connect-timeout=500ms"
})
@TestPropertySource(locations = "classpath:application-test-logging.properties")
class RedisDownDynamoTest {

    /** 비어 있는 포트를 하나 받아 바로 닫음 → 이 포트에는 Redis 가 없음 */
    private static final int DEAD_REDIS_PORT = unusedPort();

    @DynamicPropertySource
    static void localInfra(DynamicPropertyRegistry registry) {
        LocalInfra.start(); // DynamoDB Local 은 필요 (같이 뜨는 테스트용 Redis 는 이 테스트에서 쓰지 않음)
        registry.add("ticketing.aws.dynamodb-endpoint", () -> "http://localhost:" + LocalInfra.DYNAMO_PORT);
        registry.add("spring.data.redis.host", () -> "localhost");
        registry.add("spring.data.redis.port", () -> DEAD_REDIS_PORT);
    }

    @Autowired
    DynamoDbClient dynamo;
    @Autowired
    TicketingProperties props;
    @Autowired
    StringRedisTemplate redis;
    @Autowired
    DynamoReservationRepository reservations;
    @Autowired
    ReservationService service;
    @Autowired
    StockInventoryService inventory;
    @Autowired
    StockService stockService;
    @Autowired
    StockRestoreService restoreService;

    @BeforeEach
    void createTables() {
        TableDefinitions.createAll(dynamo, props.tables());
    }

    @Test
    void 테스트_전제_Redis에_실제로_연결되지_않는다() {
        // 이 전제가 깨지면(누군가 그 포트에 Redis 를 띄움) 아래 테스트들이 Redis 장애를 확인하지 못함
        assertThatThrownBy(() -> redis.opsForValue().get("ping-check")).isInstanceOf(RuntimeException.class);
    }

    @Test
    void Redis가_꺼져도_접수부터_CONFIRMED_매진_FAILED까지_정상_처리된다() throws Exception {
        String ticket = newTicketId();
        inventory.initialize(ticket, 1, 1);

        // 매진 빠른 거절(CacheSoldOutChecker)은 Redis 를 못 읽으면 막지 않고 워커에게 넘김
        String first = service.accept("U1", new ReservationCreateRequest(ticket, List.of(), 1)).reservationId();
        assertThat(waitUntilProcessed("U1", first).status()).isEqualTo(ReservationStatus.CONFIRMED);
        assertThat(inventory.sumRemainingFromDb(ticket)).isZero();

        // 매진 플래그를 Redis 에 못 써도 DynamoDB 가 재고 부족을 판단 → 초과 판매 없음
        String second = service.accept("U2", new ReservationCreateRequest(ticket, List.of(), 1)).reservationId();
        ReservationDetailResponse r2 = waitUntilProcessed("U2", second);
        assertThat(r2.status()).isEqualTo(ReservationStatus.FAILED);
        assertThat(r2.failReason()).isEqualTo("SOLD_OUT");
        assertThat(inventory.sumRemainingFromDb(ticket)).isZero();
    }

    @Test
    void Redis가_꺼져도_잔여_재고는_DynamoDB_합계로_조회된다() {
        String ticket = newTicketId();
        inventory.initialize(ticket, 10, 3);
        String rid = pending(ticket, 2);

        assertThat(stockService.deduct(rid, ticket, 2, paymentDeadline())).isEqualTo(DeductResult.CONFIRMED);

        assertThat(inventory.getRemaining(ticket)).isEqualTo(8);
    }

    @Test
    void Redis가_꺼져도_재고_복구가_된다() {
        String ticket = newTicketId();
        inventory.initialize(ticket, 3, 2);
        String rid = pending(ticket, 2);
        assertThat(stockService.deduct(rid, ticket, 2, paymentDeadline())).isEqualTo(DeductResult.CONFIRMED);
        assertThat(inventory.sumRemainingFromDb(ticket)).isEqualTo(1);

        assertThat(restoreService.restore(rid, RestoreReason.PAYMENT_FAILED)).isEqualTo(RestoreResult.RESTORED);

        assertThat(reservations.findById(rid).orElseThrow().getStatus())
                .isEqualTo(ReservationStatus.CANCELLED_RESTORED);
        assertThat(inventory.sumRemainingFromDb(ticket)).isEqualTo(3);
    }

    private ReservationDetailResponse waitUntilProcessed(String userId, String id) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            ReservationDetailResponse r = service.get(userId, id);
            if (r.status() != ReservationStatus.PENDING) {
                return r;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("워커가 10초 안에 처리하지 못했습니다: " + id);
    }

    private String pending(String ticket, int quantity) {
        String rid = UUID.randomUUID().toString();
        reservations.insertIfAbsent(new Reservation(rid, "user-" + rid.substring(0, 8), ticket, quantity));
        return rid;
    }

    private static String newTicketId() {
        return "T-" + UUID.randomUUID();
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
