package com.ticketing.reservation.repository;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Repository;

import com.ticketing.infra.dynamo.Attr;
import com.ticketing.infra.dynamo.TicketingProperties;
import com.ticketing.infra.dynamo.Times;
import com.ticketing.reservation.domain.Reservation;
import com.ticketing.reservation.domain.ReservationStatus;

import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse;
import software.amazon.awssdk.services.dynamodb.model.QueryResponse;

/**
 * ① reservations 테이블 (DynamoDB). ticketing.storage=dynamodb 일 때 InMemoryReservationRepository 대신 쓰입니다.
 *
 * 속성 이름은 ERD(DynamoDB 기준)와 같은 snake_case 이고, 재고 차감·복구(DynamoStockService, StockRestoreService)도
 * 같은 이름으로 이 테이블을 조건부 수정합니다.
 */
@Repository
@ConditionalOnProperty(name = "ticketing.storage", havingValue = TicketingProperties.DYNAMODB)
public class DynamoReservationRepository implements ReservationRepository {

    private final DynamoDbClient dynamo;
    private final String table;

    public DynamoReservationRepository(DynamoDbClient dynamo, TicketingProperties props) {
        this.dynamo = dynamo;
        this.table = props.tables().reservations();
    }

    /** 같은 reservation_id 가 이미 있으면 false (조건 attribute_not_exists) */
    @Override
    public boolean insertIfAbsent(Reservation r) {
        String now = Times.now();
        Map<String, AttributeValue> item = new HashMap<>();
        item.put(Attr.RESERVATION_ID, s(r.getReservationId()));
        item.put(Attr.USER_ID, s(r.getUserId()));
        item.put(Attr.TICKET_ITEM_ID, s(r.getTicketItemId()));
        item.put(Attr.QUANTITY, AttributeValue.fromN(Integer.toString(r.getQuantity())));
        item.put(Attr.STATUS, s(r.getStatus().name()));
        item.put(Attr.CREATED_AT, s(now));
        item.put(Attr.UPDATED_AT, s(now));
        if (r.getExpiresAt() != null) {
            item.put(Attr.EXPIRES_AT, s(Times.format(r.getExpiresAt())));
        }
        if (r.getFailReason() != null) {
            item.put(Attr.FAIL_REASON, s(r.getFailReason()));
        }
        try {
            dynamo.putItem(b -> b.tableName(table)
                    .item(item)
                    .conditionExpression("attribute_not_exists(" + Attr.RESERVATION_ID + ")"));
            return true;
        } catch (ConditionalCheckFailedException duplicate) {
            return false;
        }
    }

    @Override
    public Optional<Reservation> findById(String reservationId) {
        GetItemResponse res = dynamo.getItem(b -> b.tableName(table)
                .key(Map.of(Attr.RESERVATION_ID, s(reservationId)))
                .consistentRead(true));
        if (!res.hasItem()) {
            return Optional.empty();
        }
        Map<String, AttributeValue> i = res.item();
        return Optional.of(Reservation.of(
                i.get(Attr.RESERVATION_ID).s(),
                i.get(Attr.USER_ID).s(),
                i.get(Attr.TICKET_ITEM_ID).s(),
                Integer.parseInt(i.get(Attr.QUANTITY).n()),
                ReservationStatus.valueOf(i.get(Attr.STATUS).s()),
                instantOrNull(i.get(Attr.EXPIRES_AT)),
                stringOrNull(i.get(Attr.FAIL_REASON)),
                instantOrNull(i.get(Attr.UPDATED_AT))));
    }

    /**
     * status 가 expected 일 때만 next 로 바꿉니다 (조건식). InMemory 구현과 같게 expiresAt·failReason 은 넘어온 값으로
     * 덮어쓰고, null 이면 속성을 지웁니다.
     */
    @Override
    public boolean transitionStatus(String id, ReservationStatus expected, ReservationStatus next,
                                    Instant expiresAt, String failReason) {
        Map<String, String> names = new HashMap<>(Map.of(
                "#s", Attr.STATUS, "#u", Attr.UPDATED_AT, "#e", Attr.EXPIRES_AT, "#f", Attr.FAIL_REASON));
        Map<String, AttributeValue> values = new HashMap<>(Map.of(
                ":next", s(next.name()),
                ":expected", s(expected.name()),
                ":now", s(Times.now())));

        StringBuilder set = new StringBuilder("SET #s = :next, #u = :now");
        StringBuilder remove = new StringBuilder();
        if (expiresAt != null) {
            set.append(", #e = :e");
            values.put(":e", s(Times.format(expiresAt)));
        } else {
            remove.append("#e");
        }
        if (failReason != null) {
            set.append(", #f = :f");
            values.put(":f", s(failReason));
        } else {
            remove.append(remove.isEmpty() ? "#f" : ", #f");
        }
        String update = remove.isEmpty() ? set.toString() : set + " REMOVE " + remove;

        try {
            dynamo.updateItem(b -> b.tableName(table)
                    .key(Map.of(Attr.RESERVATION_ID, s(id)))
                    .updateExpression(update)
                    .conditionExpression("#s = :expected")
                    .expressionAttributeNames(names)
                    .expressionAttributeValues(values));
            return true;
        } catch (ConditionalCheckFailedException notExpected) {
            return false; // 없거나 상태가 다름
        }
    }

    /**
     * 결제 완료: CONFIRMED → PAID. 결제 기한 안(expires_at > 지금)일 때만 성공.
     * false 면 이미 만료·결제됐다는 뜻이므로 결제 API는 409 를 돌려주면 됩니다.
     * 만료 복구(StockRestoreService)와 동시에 와도 조건식 때문에 둘 중 하나만 성공합니다.
     */
    @Override
    public boolean markPaid(String reservationId) {
        String now = Times.now();
        try {
            dynamo.updateItem(b -> b.tableName(table)
                    .key(Map.of(Attr.RESERVATION_ID, s(reservationId)))
                    .updateExpression("SET #s = :paid, #u = :now")
                    .conditionExpression("#s = :confirmed AND #e > :now")
                    .expressionAttributeNames(Map.of(
                            "#s", Attr.STATUS, "#u", Attr.UPDATED_AT, "#e", Attr.EXPIRES_AT))
                    .expressionAttributeValues(Map.of(
                            ":paid", s(ReservationStatus.PAID.name()),
                            ":confirmed", s(ReservationStatus.CONFIRMED.name()),
                            ":now", s(now))));
            return true;
        } catch (ConditionalCheckFailedException expiredOrPaid) {
            return false;
        }
    }

    /**
     * 만료 스케줄러용: 결제 기한이 지난 CONFIRMED 예매 ID 를 기한이 오래된 순으로 최대 limit 개.
     * status-expires_at-index (GSI) 를 읽습니다.
     *
     * <p>GSI 는 최종 일관성이라 방금 결제된 예매가 잠깐 섞여 나올 수 있습니다. 그래도 호출하는 쪽은
     * {@code StockRestoreService.restore(id, RestoreReason.EXPIRED)} 로 처리하면 되고, restore 가
     * "CONFIRMED 이고 기한이 지났을 때만" 조건으로 다시 확인하므로 결제된 예매가 만료되는 일은 없습니다.</p>
     */
    public List<String> findExpiredConfirmedIds(Instant now, int limit) {
        if (limit < 1) {
            throw new IllegalArgumentException("limit은 1 이상이어야 합니다: " + limit);
        }
        List<String> ids = new ArrayList<>();
        Map<String, AttributeValue> startKey = null;
        do {
            Map<String, AttributeValue> exclusiveStart = startKey;
            QueryResponse res = dynamo.query(b -> {
                b.tableName(table)
                        .indexName(Attr.EXPIRY_INDEX)
                        .keyConditionExpression("#s = :confirmed AND #e <= :now")
                        .expressionAttributeNames(Map.of("#s", Attr.STATUS, "#e", Attr.EXPIRES_AT))
                        .expressionAttributeValues(Map.of(
                                ":confirmed", s(ReservationStatus.CONFIRMED.name()),
                                ":now", s(Times.format(now))))
                        .limit(limit - ids.size());
                if (exclusiveStart != null) {
                    b.exclusiveStartKey(exclusiveStart);
                }
            });
            for (Map<String, AttributeValue> item : res.items()) {
                ids.add(item.get(Attr.RESERVATION_ID).s());
            }
            startKey = res.hasLastEvaluatedKey() && !res.lastEvaluatedKey().isEmpty() ? res.lastEvaluatedKey() : null;
        } while (startKey != null && ids.size() < limit);
        return ids;
    }

    private static AttributeValue s(String v) {
        return AttributeValue.fromS(v);
    }

    private static Instant instantOrNull(AttributeValue v) {
        return v == null ? null : Instant.parse(v.s());
    }

    private static String stringOrNull(AttributeValue v) {
        return v == null ? null : v.s();
    }
}
