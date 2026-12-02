# ASBG-Team-B-BE
교내 동아리 티켓팅 시뮬레이터 + 트래픽 분석 AWS 기반 프로젝트

[ ECS API · Worker 분리, SQS 예매 큐 및 DynamoDB·Redis 재고 처리 모듈 ]

> **담당 파트:** ECS API / Worker 분리 및 SQS 예매 요청 큐 (`이수아`), DynamoDB 재고 차감·복구 및 Redis 잔여 재고 캐시 (`맹영아`)

---

## 🛠️ 기술 스택

| 구분 | 내용 |
|---|---|
| Language | Java 21 |
| Framework | Spring Boot 4.1.3 |
| Build | Gradle (Groovy) |
| Database | PostgreSQL (AWS RDS) |
| ORM | Spring Data JPA (Hibernate) |
| 대기열 저장소 | Valkey (AWS ElastiCache, Redis 호환) - 도입 예정 |
| 기타 | Lombok, Validation, Spring Boot Actuator |
| 테스트 | JUnit, H2 (인메모리 DB, PostgreSQL 모드) |
| 인프라 | AWS (Route 53, CloudFront, WAF, ALB, ECS, CloudWatch, Parameter Store) |

---

## 🚀 시작하기

### 요구 사항
- JDK 21
- Gradle (`./gradlew`)
- (선택) AWS CLI / 로컬 DynamoDB·Redis 또는 환경 변수 설정 — 기본값은 로컬(`memory` / `localhost`) 기준으로 동작합니다.

### 1. 환경 변수 및 설정
인프라 설정이나 `TICKETING_STORAGE` 등은 코드에 하드코딩하지 않고 `src/main/resources/application.properties` 및 환경 변수로 주입합니다. 로컬 개발 환경에서는 기본값(`memory` / `localhost`)이 유지되며, AWS/ECS 환경에서는 필요한 리소스·큐·테이블·엔드포인트 값을 환경 변수로 주입해 실행합니다.

### 2. DynamoDB 테이블 구성 (AWS / CloudFormation)
AWS 환경에서 DynamoDB 테이블을 구성할 때는 저장소의 `infra/dynamodb-tables.yaml` (DynamoDB 4개 테이블 CloudFormation 템플릿)을 기준으로 프로비저닝합니다.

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

---

## 📋 협업 규칙

### 1. 브랜치 규칙
- 기본 브랜치는 `dev`, 배포용은 `main`
- 형식: `타입/영역-내용` (소문자 + 하이픈 `-`, 대문자·언더바 금지)
- 타입: `feat`, `fix`, `refactor`, `test`, `chore`, `docs`

| 구분 | 예시 |
|---|---|
| ✅ 올바른 예 | `feat/stock-registration-check`, `feat/swagger-env`, `chore/repo-templates` |
| ❌ 잘못된 예 | `feat/DTO_API` → `feat/dto-api` |

### 2. 커밋 규칙
- 형식: `타입: 내용`
- 예시
  - `feat: 재고 등록 API 추가`
  - `fix: 만료 결제 시 재고 누락 수정`
  - `refactor: 저장소 모드 설정 통일`
  - `test: 재고 동시성 테스트 추가`
  - `chore: Swagger 환경 변수 설정`

### 3. 이슈 규칙
- 제목 형식: `[타입/영역] 요약` (예: `[feat/stock] 재고 등록 API 추가`)
- 타입별 이슈 템플릿(`bug.md` / `feature.md` / `refactor.md`)을 참조하여 작성합니다.

### 4. PR 규칙
- 제목 형식: `타입: 작업내용` (예: `feat: 재고 등록 API 추가`)
- PR 템플릿을 참조하여 작성합니다.
