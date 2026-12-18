package com.ticketing.stock.cache;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import com.ticketing.infra.dynamo.TicketingProperties;

/**
 * ⑥ Redis 키 (ElastiCache)
 *
 * <pre>
 * stock:{ticket_item_id}:remaining  정수  TTL 30초   전체 잔여 재고(모든 샤드 합계)
 * stock:{ticket_item_id}:soldout    "1"   TTL 30초   매진 플래그 (API가 SQS에 넣기 전 빠른 거절)
 * </pre>
 *
 * 원칙: 캐시는 "보여주기"와 "빠른 거절"에만 씁니다. 판매 가능 여부는 항상 DynamoDB 조건부 쓰기가 판단합니다.
 * 그래서 Redis가 죽어도 예매는 계속되어야 하고, 이 클래스의 모든 메서드는 예외를 밖으로 던지지 않습니다.
 *
 * Redis 를 아예 띄우지 않은 배포(Infra enable_redis = false)에서는 {@code ticketing.stock.cache-enabled=false}로
 * 캐시를 끕니다. 그러면 Redis 를 호출하지 않으므로, 없는 주소(localhost:6379)로 접속을 시도하며
 * 호출마다 경고 로그를 남기는 일이 없습니다. (12/13 팀 부하 테스트에서 워커 로그가 1시간에 약 20만 줄 쌓였던 문제)
 */
@Component
@ConditionalOnProperty(name = "ticketing.storage", havingValue = TicketingProperties.DYNAMODB)
public class StockCache {

    private static final Logger log = LoggerFactory.getLogger(StockCache.class);

    /**
     * 키가 있을 때만 DECRBY/INCRBY. 키가 없을 때 DECRBY를 하면 0에서 시작해 -1 같은 잘못된 값이 생기므로 막습니다.
     * 키가 없으면 nil을 돌려주고, 다음 조회 때 DynamoDB에서 다시 채웁니다.
     *
     * 결과가 음수면 키를 지웁니다. 다른 요청이 "이미 이번 차감이 반영된 합계"로 키를 다시 채운 뒤에
     * 이번 DECRBY 가 늦게 도착하면 두 번 빠져 음수가 될 수 있기 때문입니다. 지우면 다음 조회 때 DynamoDB 값으로 다시 채워집니다.
     */
    private static final RedisScript<Long> INCR_IF_EXISTS = new DefaultRedisScript<>("""
            if redis.call('EXISTS', KEYS[1]) == 1 then
              local v = redis.call('INCRBY', KEYS[1], ARGV[1])
              if v < 0 then
                redis.call('DEL', KEYS[1])
                return nil
              end
              return v
            end
            return nil
            """, Long.class);

    private final StringRedisTemplate redis;
    private final Duration remainingTtl;
    private final Duration soldOutTtl;
    /** false 면 Redis 를 전혀 호출하지 않음 (조회는 empty / 매진 아님, 쓰기는 무시) */
    private final boolean enabled;

    public StockCache(StringRedisTemplate redis, TicketingProperties props) {
        this.redis = redis;
        this.remainingTtl = Duration.ofSeconds(props.stock().cacheTtlSeconds());
        // 매진 플래그도 같은 TTL. 복구 직후 늦게 도착한 markSoldOut 등으로 잘못 켜져도 TTL 안에 저절로 풀림.
        // 판매 여부는 항상 DynamoDB 조건부 쓰기가 판단하므로 플래그가 일찍 풀려도 초과 판매는 생기지 않음.
        this.soldOutTtl = remainingTtl;
        this.enabled = props.stock().cacheEnabledOrDefault();
        if (!enabled) {
            log.info("Redis 캐시 꺼짐(ticketing.stock.cache-enabled=false): 잔여 재고·매진 플래그를 캐시하지 않고 DynamoDB 만 사용");
        }
    }

    public boolean isEnabled() {
        return enabled;
    }

    public static String remainingKey(String ticketItemId) {
        return "stock:" + ticketItemId + ":remaining";
    }

    public static String soldOutKey(String ticketItemId) {
        return "stock:" + ticketItemId + ":soldout";
    }

    /** 캐시된 잔여 재고. 키가 없거나 Redis 오류면 empty */
    public Optional<Long> getRemaining(String ticketItemId) {
        if (!enabled) {
            return Optional.empty();
        }
        try {
            String value = redis.opsForValue().get(remainingKey(ticketItemId));
            return value == null ? Optional.empty() : Optional.of(Long.parseLong(value));
        } catch (RuntimeException e) {
            log.warn("Redis 잔여 재고 조회 실패 ticketItemId={}", ticketItemId, e);
            return Optional.empty();
        }
    }

    /** DynamoDB에서 다시 계산한 값을 TTL과 함께 저장 */
    public void setRemaining(String ticketItemId, long remaining) {
        if (!enabled) {
            return;
        }
        try {
            redis.opsForValue().set(remainingKey(ticketItemId), Long.toString(remaining), remainingTtl);
        } catch (RuntimeException e) {
            log.warn("Redis 잔여 재고 저장 실패 ticketItemId={}", ticketItemId, e);
        }
    }

    /** 워커가 차감에 성공한 뒤 호출 (키가 있을 때만 DECRBY) */
    public void decrement(String ticketItemId, int quantity) {
        addIfExists(ticketItemId, -quantity);
    }

    /** 만료·복구 Lambda가 재고를 되돌린 뒤 호출 (키가 있을 때만 INCRBY) */
    public void increment(String ticketItemId, int quantity) {
        addIfExists(ticketItemId, quantity);
    }

    private void addIfExists(String ticketItemId, int delta) {
        if (!enabled) {
            return;
        }
        try {
            redis.execute(INCR_IF_EXISTS, List.of(remainingKey(ticketItemId)), Integer.toString(delta));
        } catch (RuntimeException e) {
            log.warn("Redis 잔여 재고 갱신 실패 ticketItemId={} delta={}", ticketItemId, delta, e);
        }
    }

    public boolean isSoldOut(String ticketItemId) {
        if (!enabled) {
            return false; // 플래그가 없으니 막지 않고 워커(DynamoDB)에게 판단을 넘김
        }
        try {
            return Boolean.TRUE.equals(redis.hasKey(soldOutKey(ticketItemId)));
        } catch (RuntimeException e) {
            log.warn("Redis 매진 플래그 조회 실패 ticketItemId={}", ticketItemId, e);
            return false; // 모르면 막지 않고 워커(DynamoDB)에게 판단을 넘김
        }
    }

    public void markSoldOut(String ticketItemId) {
        if (!enabled) {
            return;
        }
        try {
            redis.opsForValue().set(soldOutKey(ticketItemId), "1", soldOutTtl);
        } catch (RuntimeException e) {
            log.warn("Redis 매진 플래그 저장 실패 ticketItemId={}", ticketItemId, e);
        }
    }

    /** 재고가 복구돼 다시 팔 수 있게 됐을 때 호출 */
    public void clearSoldOut(String ticketItemId) {
        if (!enabled) {
            return;
        }
        try {
            redis.delete(soldOutKey(ticketItemId));
        } catch (RuntimeException e) {
            log.warn("Redis 매진 플래그 삭제 실패 ticketItemId={}", ticketItemId, e);
        }
    }
}
