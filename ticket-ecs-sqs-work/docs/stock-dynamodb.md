# 재고 차감·복구(DynamoDB) + 잔여 재고 캐시(Redis)

> 담당: 맹영아 · 브랜치: `feat/dynamodb-stock`
> 기술 문서(설계 이유, 대안 비교): 노션 2팀 › [기술 문서] 재고 차감·복구(DynamoDB) · 잔여 재고 캐시(ElastiCache)

## 1. 저장소 모드

`ticketing.storage` 값으로 고릅니다. **기본은 `memory`라서 기존 bootRun 흐름은 그대로**입니다.

| 값 | 예매 저장소 | 재고 | 필요한 것 |
| --- | --- | --- | --- |
| `memory` (기본) | `InMemoryReservationRepository` | `StubStockService` (무제한) | 없음 |
| `dynamodb` | `DynamoReservationRepository` | `DynamoStockService` | DynamoDB, Redis |

```powershell
# 로컬 DynamoDB / Redis 에 붙여서 실행하는 예
$env:TICKETING_STORAGE="dynamodb"; $env:DYNAMODB_ENDPOINT="http://localhost:8000"; .\gradlew.bat bootRun
```

ECS에서는 `TICKETING_STORAGE=dynamodb`, `REDIS_HOST=<ElastiCache 주소>`만 주면 되고, `DYNAMODB_ENDPOINT`는 비워 둡니다(태스크 역할로 실제 DynamoDB 접속).

## 2. 테이블 (`infra/dynamodb-tables.yaml`, 아직 배포 안 함)

| 테이블 | 키 | 역할 |
| --- | --- | --- |
| ① `reservations` | `reservation_id` (+GSI `user_id`, `updated_at`) | 예매 원장 |
| ② `stock_restore_logs` | `reservation_id` | 재고 복구 이력 (예매당 1건) |
| ④ `ticket_stock` | `pk` = `{ticketItemId}#{shardNo}` / `#META` | 샤딩된 재고 |
| ⑤ `stock_deductions` | `reservation_id` | 차감 기록 (멱등성, 복구할 샤드 추적) |

- 속성 이름은 snake_case (`ticket_item_id`, `expires_at`, `fail_reason` …)
- 시각은 `2026-12-01T05:00:00.000Z`처럼 **밀리초 3자리 고정** (`Times`) → 문자열 비교 = 시간 비교
- 상태 값은 `ReservationStatus` 그대로 (PENDING, CONFIRMED, PAID, EXPIRED, CANCELLED_RESTORED, FAILED)

## 3. 워커 계약 (`StockService.deduct`) — 변경 없음

| 결과 | 예매 상태 | 워커 |
| --- | --- | --- |
| `CONFIRMED` | CONFIRMED + `expires_at`(워커가 넘긴 값) | 삭제 |
| `SOLD_OUT` | **FAILED + `fail_reason=SOLD_OUT`** | 삭제 |
| `ALREADY_PROCESSED` | 그대로 (중복 메시지) | 삭제 |
| `RESERVATION_NOT_FOUND` | 없음 | 삭제 |
| `RetryableStockException` | 그대로 | 삭제 안 함 → 재전달 → DLQ |

차감 + CONFIRMED 는 `TransactWriteItems` 한 번으로 처리합니다. 매진 처리(FAILED)는 재고를 건드리지 않으므로 별도의 조건부 쓰기(`status = PENDING`일 때만)로 처리합니다.

## 4. 다른 곳에서 쓸 수 있는 것

```java
// 재고 등록 (관리용) — 샤드 수는 1부터 시작해 부하 테스트 보고 늘리기
stockInventoryService.initialize("ITEM-1", 100, 4);

// 잔여 재고 조회 (Redis → 없으면 DynamoDB 합계, TTL 30초)
long remaining = stockInventoryService.getRemaining("ITEM-1");

// 접수 API 빠른 거절
if (stockCache.isSoldOut(ticketItemId)) { /* 409 */ }

// 결제 (CONFIRMED → PAID, 기한 안일 때만). false 면 409
dynamoReservationRepository.markPaid(reservationId);

// 만료·결제 실패·오류 시 재고 복구 (/expire, /restore API 또는 Lambda)
stockRestoreService.restore(reservationId, RestoreReason.EXPIRED); // PAYMENT_FAILED, WORKER_ERROR
```

`StockCache`, `StockInventoryService`, `StockRestoreService`, `DynamoReservationRepository`는 `dynamodb` 모드에서만 빈이 생깁니다.

## 5. 테스트

```powershell
.\gradlew.bat test
```

테스트 중에만 PC 안에 DynamoDB Local과 Redis를 띄웁니다(AWS 요금 0원, Docker 불필요).

| 테스트 | 내용 |
| --- | --- |
| `DynamoStockServiceTest` (9) | 재고 100장에 1,000건 동시 요청 → 정확히 100건 CONFIRMED, 중복 메시지 멱등, 매진 FAILED(SOLD_OUT), 캐시 |
| `StockRestoreServiceTest` (10) | 복구, 중복·동시 복구 1회만, 결제·만료 동시 발생 시 하나만 성공 |
| `DynamoReservationRepositoryTest` (7) | `ReservationRepository` 계약 (InMemory 와 같은 동작) |
| `ReservationFlowDynamoTest` (1) | 접수 API → 큐 → 워커 → DynamoDB 전체 흐름 |
