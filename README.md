# ASBG_Final_Project_Team02
교내 동아리 티켓팅 시뮬레이터 + 트래픽 분석 AWS 기반 프로젝트

[ ECS API · Worker 분리, SQS 예매 큐 및 DynamoDB·Redis 재고 처리 모듈 ]

> **담당 파트:** ECS API / Worker 분리 및 SQS 예매 요청 큐 (`이수아`), DynamoDB 재고 차감·복구 및 Redis 잔여 재고 캐시 (`맹영아`)  
> **작업 브랜치:** `각 이름에 맞게 생성`

---

## 1. 아키텍처 개요

대규모 트래픽 집중 시 요청 접수(API)와 실제 예매·재고 처리(Worker)의 부하를 격리하기 위해 **Amazon SQS**로 비동기 처리 흐름을 분리하고, **DynamoDB**(샤딩된 재고·예매 상태·멱등 기록)와 **Redis(ElastiCache)**(잔여 재고 캐시 및 매진 플래그)를 결합한 구조입니다.

```text
[Client]
   │
   ▼ (POST /api/queue/reservations, 조회/결제/취소/만료/복구/관리자/DLQ API)
[ECS API] ──(SoldOutChecker / Redis 캐시 빠른 거절)
   │
   ▼ (SendMessage)
[Amazon SQS]
   │
   ▼ (ReceiveMessage)
[ECS Worker] ──(TransactWriteItems: 샤드 재고 차감 + PENDING→CONFIRMED, stock_deductions 멱등)──> [DynamoDB]
   │                                                                                                 │
   ├── 정상 처리 완료 시 메시지 삭제(deleteMessage) ──────────────────────────────────────────────► [Redis 캐시 갱신 / 재고 복구]
   └── 예외 발생 시 미삭제(가시성 타임아웃 후 재시도 / DLQ 격리 및 관리)
```

---

## 2. 실제 폴더 구조 (ticket-ecs-sqs-work)
- 메인 소스 (src/main/java/com/ticketing/)
```Plaintext
src/main/java/com/ticketing/
 ├── TicketEcsSqsWorkApplication.java
 ├── common/
 │    ├── exception/ (BusinessException, ErrorCode, GlobalExceptionHandler)
 │    ├── filter/ (RequestIdFilter)
 │    ├── response/ (ApiResponse)
 │    └── security/ (AdminGuard)
 ├── dlq/ (DlqController, DlqEvent, DlqEventRepository, DlqService, DlqStatus, InMemoryDlqEventRepository)
 ├── infra/dynamo/ (Attr, DynamoDbConfig, TableDefinitions, TicketingProperties, Times)
 ├── messaging/ (EventType, InMemoryQueuePublisher, MessagePublisher, QueueEnvelope, ReservationMessage, SqsPublisher)
 ├── reservation/
 │    ├── controller/ (ReservationAdminController, ReservationLifecycleController, ReservationQueueController)
 │    ├── domain/ (Reservation, ReservationStatus)
 │    ├── dto/ (ReservationAcceptResponse, ReservationCreateRequest, ReservationDetailResponse, ReservationPatchRequest)
 │    ├── recovery/ (DynamoReservationRecovery, InMemoryReservationRecovery, RecoveryResponse, ReservationRecovery, ReservationRecoveryController, ReservationRecoveryService, RestoreRequest)
 │    ├── repository/ (DynamoReservationRepository, InMemoryReservationRepository, ReservationRepository)
 │    ├── service/ (ReservationAdminService, ReservationLifecycleService, ReservationService)
 │    └── soldout/ (CacheSoldOutChecker, NoopSoldOutChecker, SoldOutChecker)
 ├── stock/
 │    ├── DeductResult.java
 │    ├── DynamoStockService.java
 │    ├── RetryableStockException.java
 │    ├── StockInventoryService.java
 │    ├── StockService.java
 │    ├── StubStockService.java
 │    ├── cache/ (StockCache.java)
 │    └── restore/ (RestoreReason.java, RestoreResult.java, StockRestoreService.java)
 └── worker/ (DlqIngestWorker, PaymentProperties, ReservationProcessor, ReservationProcessorTest, ReservationSqsWorker)
 ```
 주요 파일 및 패키지 역할
- 🚀 TicketEcsSqsWorkApplication.java — 앱 실행 시작점

- 🛡️ common/ — 예외 처리, 요청 추적 ID, 공통 응답, 관리자 체크

- 🎟️ reservation/ — 예매 접수·조회·결제·취소·만료·복구·관리자 기능

- 📦 stock/ — DynamoDB 재고 차감/복구, Redis 잔여 재고 캐시, 매진 체크

- 📨 messaging/ — SQS 및 메모리 큐 메시지 발행

- ⚙️ worker/ — SQS 메시지 꺼내서 처리하는 워커

- 🚨 dlq/ — 실패 메시지 조회·재시도·삭제

- 🗄️ infra/dynamo/ — DynamoDB 클라이언트 및 테이블 설정

 ---
 
## 3. 설정, 인프라 및 테스트 (src/main/resources/, src/test/, infra/, work/)

 ```Plaintext
ticket-ecs-sqs-work/
 ├── infra/dynamodb-tables.yaml          # DynamoDB 4개 테이블 CloudFormation 템플릿
 ├── src/main/resources/application.properties
 ├── src/test/java/com/ticketing/        # API, Recovery, DynamoDB/Stock, Worker 단위·통합 테스트
 └── work/                               # 초안/참고용 작업 디렉토리 (com/ticketing 및 ECS/SQS 초안 포함)
  ```

 ## 4. 개발 및 네이밍 규칙

팀 프로젝트 병합 시 충돌을 방지하고 역할을 명확히 구분하기 위해 아래 규칙을 따릅니다.

### 클래스 및 DTO 네이밍
* 파일명·클래스명에 작성자 이름을 넣지 않고 도메인(`Reservation`, `Stock`, `Dlq` 등) + 역할 접미사(`Request`, `Response`, `Message`, `Controller`, `Service`, `Repository`, `Worker`, `Exception`)로 표기합니다.
* API 요청/응답 DTO(`*Request`, `*Response`)와 큐/메시지 전달 객체(`*Message`, `QueueEnvelope`)는 목적에 따라 분리합니다.

### 패키지 및 브랜치 분리 원칙
* 메인 실행 코드는 `com.ticketing` 루트 패키지 아래 도메인(`reservation`, `stock`, `dlq`, `messaging`, `worker`, `infra/dynamo`, `common`)별로 분리하며, 브랜치(`feat/ecs-sqs-worker` 등) 단위로 작업합니다.
* `work/` 디렉토리는 초안·참고용 작업 공간으로 구분하고, 메인 적용 코드와 혼동되지 않도록 관리합니다.
* 팀 통합 시 루트 패키지나 환경 설정이 확정되면 `package` 선언부와 프로퍼티 키를 일괄 정리합니다.

### 예외 처리 및 응답 규칙
* **도메인·비즈니스 예외 (`BusinessException`, `ErrorCode`):** 잘못된 요청, 상태 전이 불가, 존재하지 않는 리소스, 매진/만료/중복 처리 등 비즈니스 예외는 `BusinessException`과 `ErrorCode`로 명시해 던집니다.
* **전역 예외 처리 (`GlobalExceptionHandler`):** 컨트롤러에서 개별 `try-catch`를 남발하기보다 `GlobalExceptionHandler`로 일원화해 일관된 `ApiResponse` 에러 포맷과 로그를 남깁니다.
* **일시적 경합·재시도 예외 (`RetryableStockException`):** DynamoDB 샤드 경합 등 일시적 충돌은 재시도 가능한 예외(`RetryableStockException`)로 구분해 잘못된 매진(`SOLD_OUT`) 판정을 막습니다.
* **멱등성 및 상태 전이 보호:** 중복 메시지·중복 복구·결제/만료 경합 등은 조건부 쓰기(`TransactWriteItems`, `markPaid`, `stock_deductions` 기록 등)와 상태 검증으로 중복 반영을 차단합니다.

### 메시지 처리 및 워커 규칙
* **정상 처리:** `Worker`에서 비즈니스 로직이 예외 없이 완료된 경우에만 메시지를 삭제(`deleteMessage`)해 큐에서 제거합니다.
* **실패 처리:** 처리 중 예외가 발생하면 메시지를 삭제하지 않고 남겨 SQS 가시성 타임아웃(Visibility Timeout) 경과 후 재시도되거나, 재시도 횟수 초과 시 DLQ로 격리되도록 합니다.
* **DLQ 관리:** 격리된 이벤트는 `DlqController` / `DlqService`를 통해 조회, 재처리(`retry`), 삭제할 수 있도록 관리합니다.

### 환경 변수 및 설정 분리
* AWS 리전, DynamoDB 테이블명, Redis 호스트/포트, SQS 큐/DLQ URL, 저장소 모드(`TICKETING_STORAGE: memory | dynamodb`) 등 환경 의존 값은 코드에 하드코딩하지 않고 `application.properties` 및 환경 변수로 주입받습니다.
* 로컬 기본값(`memory`, `localhost`)은 유지하되, AWS/ECS 실행 환경에서는 환경 변수로 실제 리소스 주소를 주입합니다.
