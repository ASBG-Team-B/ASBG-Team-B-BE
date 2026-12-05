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

결제 기한 만료 스케줄러는 **워커 태스크에만** `TICKETING_EXPIRY_ENABLED=true`를 줍니다. API 태스크에는 주지 않습니다(기본 false).

| 설정 | 기본값 | 뜻 |
| --- | --- | --- |
| `ticketing.expiry.enabled` (`TICKETING_EXPIRY_ENABLED`) | `false` | 켜기/끄기. `dynamodb` 모드일 때만 동작 |
| `ticketing.expiry.interval` (`TICKETING_EXPIRY_INTERVAL`) | `PT1M` | 점검 주기 (이전 점검이 끝난 뒤 1분) |
| `ticketing.expiry.initial-delay` | `PT30S` | 앱 시작 후 첫 점검까지 |
| `ticketing.expiry.batch-size` | `100` | 한 번에 처리할 최대 건수. 남은 건은 다음 주기에 |
| `ticketing.expiry.failure-backoff` | `PT5M` | 데이터 문제 등으로 실패한 예매를 보류하는 시간. 계속 실패하는 건이 맨 앞을 막아 뒤의 예매가 처리되지 않는 일을 방지 (쓰기 충돌은 보류 없이 다음 주기에 재시도) |

## 2. 테이블 (`infra/dynamodb-tables.yaml`, 아직 배포 안 함)

| 테이블 | 키 | 역할 |
| --- | --- | --- |
| ① `reservations` | `reservation_id` (+GSI `user_id`·`updated_at`, +GSI `status`·`expires_at`) | 예매 원장 |
| ② `stock_restore_logs` | `reservation_id` | 재고 복구 이력 (예매당 1건) |
| ④ `ticket_stock` | `pk` = `{ticketItemId}#{shardNo}` / `#META` | 샤딩된 재고 |
| ⑤ `stock_deductions` | `reservation_id` | 차감 기록 (멱등성). `allocations`에 샤드별 차감 수량(예: `{"T100#1": 1, "T100#3": 1}`)을 남겨 복구 때 그대로 되돌림 |

- 속성 이름은 snake_case (`ticket_item_id`, `expires_at`, `fail_reason` …)
- 시각은 `2026-12-01T05:00:00.000Z`처럼 **밀리초 3자리 고정** (`Times`) → 문자열 비교 = 시간 비교
- 상태 값은 `ReservationStatus` 그대로 (PENDING, CONFIRMED, PAID, EXPIRED, CANCELLED_RESTORED, FAILED)

## 3. 워커 계약 (`StockService.deduct`) — 변경 없음

| 결과 | 예매 상태 | 워커 |
| --- | --- | --- |
| `CONFIRMED` | CONFIRMED + `expires_at`(워커가 넘긴 값) | 삭제 |
| `SOLD_OUT` | **FAILED + `fail_reason=SOLD_OUT`** (스냅샷 시점의 잔여 재고가 **요청 수량보다 적음**. 0장이라는 뜻은 아님) | 삭제 |
| `ALREADY_PROCESSED` | 그대로 (중복 메시지) | 삭제 |
| `RESERVATION_NOT_FOUND` | 없음 | 삭제 |
| `RetryableStockException` | 그대로 | 삭제 안 함 → 재전달 → DLQ |

차감 + CONFIRMED 는 `TransactWriteItems` 한 번으로 처리합니다. 매진 처리(FAILED)는 재고를 건드리지 않으므로 별도의 조건부 쓰기(`status = PENDING`일 때만)로 처리합니다.

**샤드 선택 순서**
1. 한 샤드에서 전량 차감 (무작위 샤드부터, 부족하면 다음 샤드)
2. 모든 샤드 시도가 실패하면 **수량과 관계없이** 모든 샤드를 `TransactGetItems` 스냅샷으로 다시 읽어 계획
   - 한 샤드로는 부족하지만 합계가 충분하면 → **여러 샤드에서 나눠 차감** (한 트랜잭션)
   - 시도하는 사이 다른 샤드로 재고가 복구된 경우도 여기서 다시 잡아냄
3. 스냅샷 합계가 요청 수량보다 적을 때만 `FAILED(SOLD_OUT)`

**`SOLD_OUT`의 의미와 보장 범위**
- `SOLD_OUT` = "스냅샷 시점의 잔여 재고가 **요청 수량보다 적었다**"입니다. 0장을 뜻하지 않습니다. (예: 1장 남았을 때 2장 요청 → `SOLD_OUT`)
- 보장은 **스냅샷을 읽은 시점 기준**입니다. 스냅샷을 읽은 뒤 `FAILED`를 쓰기 전에 다른 예매의 복구가 커밋되면, 이 예매는 `FAILED`로 남고 재고는 그 뒤에 다시 생길 수 있습니다. 결과는 스냅샷 시점과 일치하므로 정합성 문제는 아니고, 복구가 매진 플래그를 끄므로 이후 예매는 그 재고를 정상적으로 살 수 있습니다.
- 캐시의 매진 플래그(`stock:{id}:soldout`)는 이와 달리 **스냅샷 합계가 0일 때만** 켭니다. 1장 남았을 때 2장 요청이 `SOLD_OUT`이 돼도 1장 요청은 계속 받습니다.

**캐시**
- 잔여 재고 키와 매진 플래그 모두 TTL 30초. 늦게 도착한 갱신으로 값이 잠깐 틀려도 TTL 안에 DynamoDB 값으로 돌아옴
- 캐시 차감 결과가 음수면 키를 지워 다음 조회 때 다시 채움
- 판매 가능 여부는 항상 DynamoDB 조건부 쓰기가 판단하므로 캐시가 틀려도 초과 판매는 생기지 않음

## 4. 재고 등록 API (관리자용, `dynamodb` 모드만)

```powershell
# 등록: 201 / 값 오류 400 / 관리자 아님 403 / 이미 등록됨 409 (재등록은 팔린 재고를 덮어쓰므로 막음)
curl.exe -X POST http://localhost:8080/api/admin/stocks -H "X-User-Role: ADMIN" -H "Content-Type: application/json" `
  -d '{\"ticketItemId\":\"T100\",\"totalQuantity\":100,\"shardCount\":4}'

# 조회: 등록 정보 + 실제 잔여 재고(DynamoDB 합계) / 등록 안 됨 404
curl.exe http://localhost:8080/api/admin/stocks/T100 -H "X-User-Role: ADMIN"
```

- `ticketItemId`에 `#`은 쓸 수 없음(샤드 키 구분자), `shardCount`는 1~99(생략하면 1), `totalQuantity`는 **필수**(0 이상, 빠뜨리면 400)
- 권한은 다른 관리자 API(예매 수동 변경, DLQ)와 같은 `AdminGuard`(`X-User-Role: ADMIN`). JWT로 바뀌면 `AdminGuard`만 교체

## 5. 다른 곳에서 쓸 수 있는 것

```java
// 재고 등록 (위 API와 같음) — 샤드 수는 1부터 시작해 부하 테스트 보고 늘리기
stockInventoryService.initialize("ITEM-1", 100, 4);

// 등록된 티켓인지 (접수 API에서 등록 안 된 티켓 거절용. SoldOutChecker 와 같은 방식으로 연결할지 수아 님과 협의 중)
boolean ok = stockInventoryService.isRegistered("ITEM-1");

// 만료 스케줄러 (ExpiryScheduler, 워커에서만 켜짐): 1분마다 아래를 자동으로 함
//   기한 지난 CONFIRMED 예매를 오래된 순으로 최대 100건 찾아 restore(EXPIRED)
//   그사이 결제됐으면 조건에 걸려 복구 안 됨 / 워커 여러 대가 같은 건을 잡아도 재고는 한 번만 복구
expiryScheduler.runOnce(Instant.now()); // 테스트에서 직접 부를 때

// 잔여 재고 조회 (Redis → 없으면 DynamoDB 합계, TTL 30초)
long remaining = stockInventoryService.getRemaining("ITEM-1");

// 접수 API 매진 빠른 거절 → 수아 님 CacheSoldOutChecker 가 이미 사용 중 (409)
stockCache.isSoldOut(ticketItemId);

// 결제 (CONFIRMED → PAID, 기한 안일 때만). false 면 409
dynamoReservationRepository.markPaid(reservationId);

// 만료·결제 실패·오류 시 재고 복구 → 수아 님 /expire, /restore API (DynamoReservationRecovery) 가 이걸 부름
stockRestoreService.restore(reservationId, RestoreReason.EXPIRED); // PAYMENT_FAILED, WORKER_ERROR
```

`StockCache`, `StockInventoryService`, `StockRestoreService`, `DynamoReservationRepository`는 `dynamodb` 모드에서만 빈이 생깁니다.

## 6. 테스트

```powershell
.\gradlew.bat test
```

테스트 중에만 PC 안에 DynamoDB Local과 Redis를 띄웁니다(AWS 요금 0원, Docker 불필요).

| 테스트 | 내용 |
| --- | --- |
| `DynamoStockServiceTest` (16) | 재고 100장에 1,000건 동시 요청 → 정확히 100건 CONFIRMED, 2장씩 동시 요청에도 재고가 남지 않음(여러 샤드 나눠 차감), 중복 메시지 멱등, 매진 FAILED(SOLD_OUT), 캐시 음수 방지·매진 플래그 TTL |
| `StockRestoreServiceTest` (13) | 복구(여러 샤드 포함), 중복·동시 복구 1회만, 결제·만료를 같은 순간에 출발시켜(CountDownLatch) 기한 전엔 결제만·기한 후엔 만료만 성공, 기한 경계에서도 둘 다 성공하지 않음 |
| `SoldOutDecisionRaceTest` (3) | DynamoDB 호출을 가로채 "모든 샤드 시도 실패 직후 복구"를 재현 → 매진이 아니라 CONFIRMED, 다시 확인해도 없을 때만 매진 |
| `DynamoReservationRepositoryTest` (7) | `ReservationRepository` 계약 (InMemory 와 같은 동작) |
| `ReservationFlowDynamoTest` (1) | 접수 API → 큐 → 워커 → DynamoDB 전체 흐름 |
| `StockAdminControllerTest` (10) | 재고 등록 API: 201·샤드 분배, 재등록 409(팔린 재고 유지), 미등록 조회 404, 잘못된 값·총 재고 누락 400, 관리자 아니면 403 |
| `ExpiryIndexTest` (3) | 만료 GSI: 기한 지난 CONFIRMED만 찾음(결제·기한 전·PENDING 제외), 오래된 순·limit, 찾아서 복구하면 인덱스에서 빠짐 |
| `ExpirySchedulerDynamoTest` (4) | 스케줄러: 기본값이면 꺼짐, 기한 지난 예매만 EXPIRED·재고 복구(기한 전·결제된 예매는 그대로), 다시 돌려도 이중 복구 없음, 워커 두 대가 동시에 돌아도 재고는 한 번만 복구 |
| `ExpirySchedulerEnabledTest` (1) | `ticketing.expiry.enabled=true` 이면 스케줄러가 켜짐 |
| `ExpirySchedulerTest` (6) | 한 건이 실패(충돌·오류)해도 나머지는 계속 처리하고 결과 집계, 찾기 단계가 실패해도 주기 실행이 멈추지 않음, 계속 실패하는 예매가 배치를 채워도 다음 주기에 그 뒤 예매까지 처리(보류 5분 뒤 재시도), 쓰기 충돌은 보류 없이 바로 재시도 |
| `ExpiredPaymentStockLeakDynamoTest` (1) | 결제 기한이 지난 예매에 결제를 시도해 409·EXPIRED가 된 뒤에도, 만료 복구를 부르면 재고가 돌아옴 (만료 결제 시 재고 누락 재발 방지) |
| `RedisDownDynamoTest` (4) | Redis가 꺼져 있어도(연결되지 않는 포트) 접수 → CONFIRMED → 매진 FAILED(SOLD_OUT), 잔여 재고는 DynamoDB 합계로 조회, 재고 복구까지 정상 동작 |
| `StockMetricsLogTest` (10) | 차감·복구마다 `stock.metrics` JSON 한 줄: 결과·샤드 수·처리 시간, 여러 샤드 나눠 차감, 매진·중복 메시지·복구 사유, HTTP 요청이면 `service=api`와 `run_id`, 처리량 제한 취소는 재시도하되 충돌로 세지 않고 실제 `TransactionConflict`만 충돌로 셈 |
| `StockMetricsJsonTest` (6) | 지표 JSON 형식(snake_case, `ts`·`service`·`run_id`, 값 없는 필드 생략), 특수 문자 이스케이프, `run_id` 없으면 `none`, 기록에 실패해도 예외를 밖으로 던지지 않음 |
