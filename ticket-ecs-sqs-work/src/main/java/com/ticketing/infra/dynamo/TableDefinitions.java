package com.ticketing.infra.dynamo;

import com.ticketing.infra.dynamo.TicketingProperties;

import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeDefinition;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.CreateTableRequest;
import software.amazon.awssdk.services.dynamodb.model.GlobalSecondaryIndex;
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.Projection;
import software.amazon.awssdk.services.dynamodb.model.ProjectionType;
import software.amazon.awssdk.services.dynamodb.model.ResourceInUseException;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;

/**
 * 테이블 4개(① reservations, ② stock_restore_logs, ④ ticket_stock, ⑤ stock_deductions)의 키 구조.
 * 로컬 테스트에서 테이블을 만들 때 쓰고, 실제 AWS용은 infra/dynamodb-tables.yaml 에 같은 내용이 있습니다.
 *
 * DynamoDB는 키 속성만 미리 정의하고, 나머지 속성(status, remaining 등)은 아이템을 쓸 때 자유롭게 넣습니다.
 */
public final class TableDefinitions {

    private TableDefinitions() {
    }

    public static void createAll(DynamoDbClient client, TicketingProperties.Tables tables) {
        // ① reservations: PK reservation_id
        //    GSI 1: "내 예매 목록"용 (user_id, updated_at)
        //    GSI 2: 만료 스케줄러용 (status, expires_at). expires_at 이 있는 예매만 인덱스에 들어감(희소 인덱스)
        create(client, CreateTableRequest.builder()
                .tableName(tables.reservations())
                .billingMode(BillingMode.PAY_PER_REQUEST)
                .attributeDefinitions(
                        attr(Attr.RESERVATION_ID),
                        attr(Attr.USER_ID),
                        attr(Attr.UPDATED_AT),
                        attr(Attr.STATUS),
                        attr(Attr.EXPIRES_AT))
                .keySchema(hash(Attr.RESERVATION_ID))
                .globalSecondaryIndexes(
                        GlobalSecondaryIndex.builder()
                                .indexName(Attr.USER_INDEX)
                                .keySchema(hash(Attr.USER_ID), range(Attr.UPDATED_AT))
                                .projection(Projection.builder().projectionType(ProjectionType.ALL).build())
                                .build(),
                        GlobalSecondaryIndex.builder()
                                .indexName(Attr.EXPIRY_INDEX)
                                .keySchema(hash(Attr.STATUS), range(Attr.EXPIRES_AT))
                                .projection(Projection.builder().projectionType(ProjectionType.KEYS_ONLY).build())
                                .build())
                .build());

        // ④ ticket_stock: PK pk = "{ticket_item_id}#{shard_no}" 또는 "{ticket_item_id}#META"
        create(client, CreateTableRequest.builder()
                .tableName(tables.ticketStock())
                .billingMode(BillingMode.PAY_PER_REQUEST)
                .attributeDefinitions(attr(Attr.PK))
                .keySchema(hash(Attr.PK))
                .build());

        // ⑤ stock_deductions: PK reservation_id (예매당 차감 1회 → 멱등성)
        create(client, CreateTableRequest.builder()
                .tableName(tables.stockDeductions())
                .billingMode(BillingMode.PAY_PER_REQUEST)
                .attributeDefinitions(attr(Attr.RESERVATION_ID))
                .keySchema(hash(Attr.RESERVATION_ID))
                .build());

        // ② stock_restore_logs: PK reservation_id (예매당 복구 1회)
        create(client, CreateTableRequest.builder()
                .tableName(tables.stockRestoreLogs())
                .billingMode(BillingMode.PAY_PER_REQUEST)
                .attributeDefinitions(attr(Attr.RESERVATION_ID))
                .keySchema(hash(Attr.RESERVATION_ID))
                .build());
    }

    private static void create(DynamoDbClient client, CreateTableRequest request) {
        try {
            client.createTable(request);
            client.waiter().waitUntilTableExists(b -> b.tableName(request.tableName()));
        } catch (ResourceInUseException alreadyExists) {
            // 이미 있으면 그대로 둠
        }
    }

    private static AttributeDefinition attr(String name) {
        return AttributeDefinition.builder().attributeName(name).attributeType(ScalarAttributeType.S).build();
    }

    private static KeySchemaElement hash(String name) {
        return KeySchemaElement.builder().attributeName(name).keyType(KeyType.HASH).build();
    }

    private static KeySchemaElement range(String name) {
        return KeySchemaElement.builder().attributeName(name).keyType(KeyType.RANGE).build();
    }
}
