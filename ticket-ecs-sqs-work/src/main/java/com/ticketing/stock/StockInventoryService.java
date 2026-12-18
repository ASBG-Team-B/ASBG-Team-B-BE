package com.ticketing.stock;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.stereotype.Service;

import com.ticketing.stock.cache.StockCache;
import com.ticketing.infra.dynamo.TicketingProperties;
import com.ticketing.infra.dynamo.Attr;
import com.ticketing.infra.dynamo.Times;

import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.Get;
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse;
import software.amazon.awssdk.services.dynamodb.model.ItemResponse;
import software.amazon.awssdk.services.dynamodb.model.Put;
import software.amazon.awssdk.services.dynamodb.model.TransactGetItem;
import software.amazon.awssdk.services.dynamodb.model.TransactGetItemsResponse;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem;
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException;

/**
 * ④ ticket_stock (샤딩된 재고) 관리와 잔여 재고 조회.
 *
 * 재고 100장을 샤드 4개로 나누면 T100#0=25, T100#1=25, T100#2=25, T100#3=25 아이템이 생깁니다.
 * 쓰기가 아이템 하나에 몰리지 않고 4곳으로 흩어져 핫 파티션을 피합니다.
 */
@Service
@ConditionalOnProperty(name = "ticketing.storage", havingValue = TicketingProperties.DYNAMODB)
public class StockInventoryService {

    /** TransactWriteItems 는 한 번에 최대 100개 → META 1개 + 샤드 99개 */
    public static final int MAX_SHARDS = 99;

    private final DynamoDbClient dynamo;
    private final StockCache cache;
    private final String table;
    /** shard_count 는 초기화 후 바뀌지 않으므로 메모리에 캐시 */
    private final Map<String, Integer> shardCountCache = new ConcurrentHashMap<>();

    public StockInventoryService(DynamoDbClient dynamo, StockCache cache, TicketingProperties props) {
        this.dynamo = dynamo;
        this.cache = cache;
        this.table = props.tables().ticketStock();
    }

    /**
     * 티켓 재고 등록. 총 재고를 샤드 수로 균등하게 나누고, 나머지는 0번 샤드에 넣습니다.
     * 같은 ticketItemId로 두 번 호출하면 META 조건(attribute_not_exists)에 걸려
     * {@link StockAlreadyRegisteredException} 이 납니다. (이미 팔린 재고를 덮어쓰지 않도록 재등록은 막음)
     *
     * @return 방금 등록한 정보. 등록 직후라 판매된 것이 없으므로 잔여 재고 = totalQuantity 입니다.
     *         호출하는 쪽이 등록 결과를 DynamoDB 에서 다시 읽지 않아도 되게 돌려줍니다
     *         (다시 읽다가 실패하면 이미 등록됐는데 오류로 응답하게 되므로).
     */
    public StockInfo initialize(String ticketItemId, int totalQuantity, int shardCount) {
        if (shardCount < 1 || shardCount > MAX_SHARDS) {
            throw new IllegalArgumentException("shardCount는 1~" + MAX_SHARDS + " 사이여야 합니다: " + shardCount);
        }
        if (totalQuantity < 0) {
            throw new IllegalArgumentException("totalQuantity는 0 이상이어야 합니다: " + totalQuantity);
        }
        String now = Times.now();
        List<TransactWriteItem> items = new ArrayList<>();

        items.add(TransactWriteItem.builder().put(Put.builder()
                .tableName(table)
                .item(Map.of(
                        Attr.PK, s(Attr.metaPk(ticketItemId)),
                        Attr.TICKET_ITEM_ID, s(ticketItemId),
                        Attr.SHARD_COUNT, n(shardCount),
                        Attr.TOTAL_QUANTITY, n(totalQuantity),
                        Attr.UPDATED_AT, s(now)))
                .conditionExpression("attribute_not_exists(" + Attr.PK + ")")
                .build()).build());

        int base = totalQuantity / shardCount;
        int rest = totalQuantity % shardCount;
        for (int i = 0; i < shardCount; i++) {
            int remaining = base + (i == 0 ? rest : 0);
            items.add(TransactWriteItem.builder().put(Put.builder()
                    .tableName(table)
                    .item(Map.of(
                            Attr.PK, s(Attr.shardPk(ticketItemId, i)),
                            Attr.TICKET_ITEM_ID, s(ticketItemId),
                            Attr.SHARD_NO, n(i),
                            Attr.REMAINING, n(remaining),
                            Attr.UPDATED_AT, s(now)))
                    .conditionExpression("attribute_not_exists(" + Attr.PK + ")")
                    .build()).build());
        }

        try {
            dynamo.transactWriteItems(b -> b.transactItems(items));
        } catch (TransactionCanceledException e) {
            if (e.hasCancellationReasons() && !e.cancellationReasons().isEmpty()
                    && "ConditionalCheckFailed".equals(e.cancellationReasons().get(0).code())) {
                throw new StockAlreadyRegisteredException(ticketItemId);
            }
            throw e;
        }
        shardCountCache.put(ticketItemId, shardCount);
        cache.setRemaining(ticketItemId, totalQuantity);
        if (totalQuantity > 0) {
            cache.clearSoldOut(ticketItemId);
        } else {
            cache.markSoldOut(ticketItemId);
        }
        return new StockInfo(ticketItemId, totalQuantity, shardCount, now);
    }

    /** 등록 정보(META 아이템). 등록 안 된 티켓이면 empty */
    public Optional<StockInfo> find(String ticketItemId) {
        GetItemResponse res = dynamo.getItem(b -> b.tableName(table)
                .key(Map.of(Attr.PK, s(Attr.metaPk(ticketItemId))))
                .consistentRead(true));
        if (!res.hasItem()) {
            return Optional.empty();
        }
        Map<String, AttributeValue> i = res.item();
        int shards = Integer.parseInt(i.get(Attr.SHARD_COUNT).n());
        shardCountCache.putIfAbsent(ticketItemId, shards);
        return Optional.of(new StockInfo(
                ticketItemId,
                Integer.parseInt(i.get(Attr.TOTAL_QUANTITY).n()),
                shards,
                i.get(Attr.UPDATED_AT).s()));
    }

    /**
     * 재고가 등록된 티켓인지. 접수 API에서 등록 안 된 티켓을 바로 거절할 때 쓰는 용도입니다.
     * 한 번 확인된 티켓은 메모리에 남겨(등록은 지워지지 않음) 다음부터 DynamoDB를 읽지 않습니다.
     */
    public boolean isRegistered(String ticketItemId) {
        return shardCountCache.containsKey(ticketItemId) || find(ticketItemId).isPresent();
    }

    /** META 아이템의 shard_count */
    public int shardCount(String ticketItemId) {
        return shardCountCache.computeIfAbsent(ticketItemId, id -> {
            GetItemResponse res = dynamo.getItem(b -> b.tableName(table)
                    .key(Map.of(Attr.PK, s(Attr.metaPk(id))))
                    .consistentRead(true));
            if (!res.hasItem()) {
                throw new IllegalStateException("재고가 등록되지 않은 티켓입니다: " + id);
            }
            return Integer.parseInt(res.item().get(Attr.SHARD_COUNT).n());
        });
    }

    /**
     * 잔여 재고 조회 (화면 표시용).
     * Redis에 있으면 그 값, 없으면 모든 샤드를 BatchGetItem으로 읽어 합계를 구하고 Redis에 다시 채웁니다.
     */
    public long getRemaining(String ticketItemId) {
        return cache.getRemaining(ticketItemId).orElseGet(() -> {
            long sum = sumRemainingFromDb(ticketItemId);
            cache.setRemaining(ticketItemId, sum);
            return sum;
        });
    }

    /** DynamoDB 기준 실제 잔여 재고 합계 (캐시를 거치지 않음) */
    public long sumRemainingFromDb(String ticketItemId) {
        return readShardRemaining(ticketItemId).values().stream().mapToLong(Long::longValue).sum();
    }

    /**
     * 관리자 화면 표시용 잔여 재고 합계. 샤드마다 강한 일관 읽기(GetItem, ConsistentRead)로 읽어 더합니다.
     * (BatchGetItem 은 ECS 태스크 역할 IAM 정책에 없어서, 이미 허용된 GetItem 을 샤드 수만큼 호출합니다.
     *  관리자 전용·저빈도 API 라 호출 수는 문제가 되지 않습니다.)
     *
     * <p>{@link #sumRemainingFromDb}의 스냅샷 읽기(TransactGetItems)는 진행 중인 차감 트랜잭션과 겹치면 충돌로 취소되어,
     * 판매가 몰리는 동안에는 재시도를 다 쓰고 {@link RetryableStockException}(API 503)이 날 수 있습니다
     * (12/13 팀 부하 테스트에서 관리자 조회가 3번 실패). 일반 읽기는 트랜잭션과 충돌하지 않고 마지막으로 커밋된 값을 돌려줍니다.</p>
     *
     * <p>대신 샤드마다 읽는 시점이 조금씩 달라, 판매 중에는 합계가 한순간의 정확한 값이 아닐 수 있습니다.
     * 판매가 끝나면(쓰기가 멈추면) 정확한 값입니다. 화면 표시용이라 이 오차를 허용하고,
     * 매진 판단처럼 결과가 되돌릴 수 없는 곳은 계속 스냅샷 읽기를 씁니다.</p>
     */
    public long sumRemainingForDisplay(String ticketItemId) {
        int shards = shardCount(ticketItemId);
        long sum = 0;
        for (int i = 0; i < shards; i++) {
            String pk = Attr.shardPk(ticketItemId, i);
            GetItemResponse res = dynamo.getItem(b -> b.tableName(table)
                    .key(Map.of(Attr.PK, s(pk)))
                    .consistentRead(true)
                    .projectionExpression("#r")
                    .expressionAttributeNames(Map.of("#r", Attr.REMAINING)));
            if (res.hasItem()) {
                sum += Long.parseLong(res.item().get(Attr.REMAINING).n());
            }
        }
        return sum;
    }

    /**
     * 샤드별 잔여 재고. 키는 샤드 pk(예: T100#3).
     * 여러 샤드에서 나눠 차감할 계획을 세울 때와 합계(매진 판단, 캐시 채우기)를 구할 때 씁니다.
     *
     * <p>TransactGetItems 로 모든 샤드를 <b>한순간의 모습(스냅샷)</b>으로 읽습니다.
     * BatchGetItem 은 아이템마다 따로 읽어서, 읽는 사이 복구·구매가 섞이면 실제로는 재고가 있는데
     * 합계가 부족하게 보일 수 있습니다(예: [1,1] 을 읽는 도중 A 에 복구 +2, B 에서 구매 -1 → {A=1, B=0} 으로 보임).
     * 샤드는 최대 {@value #MAX_SHARDS}개라 TransactGetItems 한도(100개) 안에서 한 번에 읽힙니다.</p>
     *
     * <p>진행 중인 쓰기 트랜잭션과 겹치면 TransactionCanceledException 이 나므로 짧게 쉬고 다시 읽습니다.</p>
     */
    public Map<String, Long> readShardRemaining(String ticketItemId) {
        int shards = shardCount(ticketItemId);
        List<TransactGetItem> gets = new ArrayList<>();
        for (int i = 0; i < shards; i++) {
            String pk = Attr.shardPk(ticketItemId, i);
            gets.add(TransactGetItem.builder().get(Get.builder()
                    .tableName(table)
                    .key(Map.of(Attr.PK, s(pk)))
                    .projectionExpression("#pk, #r")
                    .expressionAttributeNames(Map.of("#pk", Attr.PK, "#r", Attr.REMAINING))
                    .build()).build());
        }

        for (int attempt = 0; ; attempt++) {
            try {
                TransactGetItemsResponse res = dynamo.transactGetItems(b -> b.transactItems(gets));
                Map<String, Long> result = new HashMap<>();
                for (ItemResponse item : res.responses()) {
                    if (item.hasItem()) {
                        result.put(item.item().get(Attr.PK).s(), Long.parseLong(item.item().get(Attr.REMAINING).n()));
                    }
                }
                return result;
            } catch (TransactionCanceledException conflict) {
                if (attempt >= SNAPSHOT_READ_RETRIES) {
                    throw new RetryableStockException(
                            "재고 샤드를 일관되게 읽지 못해 나중에 다시 시도합니다. ticketItemId=" + ticketItemId, conflict);
                }
                sleepQuietly(5L * (attempt + 1));
            }
        }
    }

    private static final int SNAPSHOT_READ_RETRIES = 5;

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("재고 조회 중 인터럽트", ie);
        }
    }

    private static AttributeValue s(String v) {
        return AttributeValue.fromS(v);
    }

    private static AttributeValue n(int v) {
        return AttributeValue.fromN(Integer.toString(v));
    }
}
