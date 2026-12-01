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
_팀 병합 충돌 방지와 역할 분리를 위해 아래 규칙을 따릅니다._

### 🏷️ 클래스 및 DTO 네이밍

○ 작성자명 배제, 도메인 + 역할 접미사 사용

○ API DTO(*Request/*Response)와 큐 메시지(*Message/QueueEnvelope) 분리

### 📂 패키지 및 브랜치 분리

○ com.ticketing 도메인별 분리 및 feat/ecs-sqs-worker 브랜치 작업

○ work/ 초안 분리, 병합 시 패키지·설정 일괄 정리

### 🚨 예외 처리 및 응답 규칙

○ 비즈니스 예외(BusinessException, ErrorCode) 명시

○ GlobalExceptionHandler로 ApiResponse 포맷·로그 통합

○ RetryableStockException으로 일시 경합 분리 (SOLD_OUT 오판 방지)

○ 조건부 쓰기(TransactWriteItems, markPaid, stock_deductions)·상태 검증으로 중복 방지

### ⚙️ 메시지 처리 및 워커 규칙

○ 성공 시만 deleteMessage 삭제

○ 실패 시 미삭제(가시성 타임아웃 후 재시도·DLQ 이동)

○ DlqController / DlqService로 조회·재시도·삭제

### 🔧 환경 변수 및 설정 분리

○ 인프라 설정·TICKETING_STORAGE 하드코딩 금지, application.properties·환경 변수 주입

○ 로컬(memory/localhost) 기본값 유지, AWS/ECS는 환경 변수 주입
