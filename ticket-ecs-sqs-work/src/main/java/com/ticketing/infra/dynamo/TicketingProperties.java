package com.ticketing.infra.dynamo;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * application.properties 의 ticketing.* 설정값.
 *
 * @param storage memory(기본, 인메모리 + Stub) 또는 dynamodb(DynamoDB + Redis)
 */
@ConfigurationProperties(prefix = "ticketing")
public record TicketingProperties(String storage, Aws aws, Tables tables, Stock stock) {

    /** ticketing.storage 값이 이것일 때 DynamoDB·Redis 빈들이 켜집니다. */
    public static final String DYNAMODB = "dynamodb";

    /**
     * @param region           AWS 리전 (예: ap-northeast-2)
     * @param dynamodbEndpoint 비우면 실제 AWS, 값이 있으면 그 주소(DynamoDB Local 등)로 접속
     */
    public record Aws(String region, String dynamodbEndpoint) {
    }

    public record Tables(String reservations, String ticketStock, String stockDeductions,
                         String stockRestoreLogs) {
    }

    /**
     * @param maxConflictRetries 같은 아이템에서 TransactionConflict 가 났을 때 재시도 횟수
     * @param cacheTtlSeconds    Redis 잔여 재고 키의 TTL(초)
     * @param cacheEnabled       Redis 캐시 사용 여부. Redis 를 끈 배포(Infra enable_redis = false)에서는 false 로 두어
     *                           없는 Redis 에 접속을 시도하지 않게 함. 값이 없으면 켜짐
     */
    public record Stock(int maxConflictRetries, int cacheTtlSeconds, Boolean cacheEnabled) {

        public boolean cacheEnabledOrDefault() {
            return cacheEnabled == null || cacheEnabled;
        }
    }
}
