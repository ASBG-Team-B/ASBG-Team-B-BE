# 재고·예매 저장소(DynamoDB·ElastiCache) 배포 정보

> 담당: 맹영아 · 관련 이슈: #9 (ECS 환경 변수·AWS 연동), #10 (전체 모드 전환)
> 사용법·동작 설명은 [stock-dynamodb.md](stock-dynamodb.md) 참고

ECS에서 `TICKETING_STORAGE=dynamodb`로 띄울 때 재고 쪽에서 필요한 것만 모았습니다.
SQS·DLQ·Swagger 설정은 예매 API/워커 쪽(이수아 님) 문서를 따릅니다.

## 1. 만들 AWS 리소스

> **팀 인프라는 Terraform 레포 [`ASBG-Team-B-Infra`](https://github.com/ASBG-Team-B/ASBG-Team-B-Infra)에서 한 번에 만듭니다.** 재고 쪽은 `modules/reservation`의 `dynamodb.tf`·`elasticache.tf`·`iam_stock.tf` (Infra PR #1). 아래 CloudFormation은 Terraform 없이 테이블만 따로 만들어 볼 때 쓰는 예비 방법입니다.

| 리소스 | 만드는 방법 | 요금 |
| --- | --- | --- |
| DynamoDB 테이블 4개 | Terraform `modules/reservation/dynamodb.tf` (예비: `infra/dynamodb-tables.yaml`) | 온디맨드: 요청 수·저장 용량만큼. 켜 두기만 하면 거의 0원 |
| ElastiCache (Redis OSS) | Terraform `modules/reservation/elasticache.tf`, `enable_redis = true`일 때만 생성 | **켜 둔 시간만큼 과금** → 테스트하는 날에만 켜고 끝나면 `false`로 apply |

```bash
# 팀 Terraform (Infra 레포 envs/dev 에서, 비용이 생기므로 팀과 일정 정한 뒤)
terraform plan -var enable_redis=true
terraform apply -var enable_redis=true
# 테스트가 끝나면 Redis만 끄기
terraform apply -var enable_redis=false
```

- Terraform으로 만들면 테이블 이름에 `team2-ticket-` 접두어가 붙습니다. ECS에는 `stock_container_environment` 출력값을 그대로 넣으면 됩니다(4번 참고).

## 2. DynamoDB 테이블

| 테이블 | 파티션 키 | 인덱스(GSI) | 용도 |
| --- | --- | --- | --- |
| `reservations` | `reservation_id` (S) | `user_id-updated_at-index` (user_id, updated_at), `status-expires_at-index` (status, expires_at, KEYS_ONLY) | 예매 원장, 내 예매 목록, 만료 대상 찾기 |
| `ticket_stock` | `pk` (S) = `{ticketItemId}#{샤드번호}` / `{ticketItemId}#META` | 없음 | 샤딩된 재고 |
| `stock_deductions` | `reservation_id` (S) | 없음 | 차감 기록(중복 차감 방지, 복구할 샤드 기록) |
| `stock_restore_logs` | `reservation_id` (S) | 없음 | 복구 이력 |

- 모두 온디맨드(`PAY_PER_REQUEST`), 리전 `ap-northeast-2`
- 속성 이름은 snake_case, 시각은 `2026-12-01T05:00:00.000Z`처럼 밀리초 3자리 고정
- 앱은 테이블을 **만들지 않습니다**(테이블 생성 권한 불필요). 반드시 배포 전에 CloudFormation으로 만들어 두기

## 3. ElastiCache (Redis)

| 항목 | 권장 값 | 이유 |
| --- | --- | --- |
| 엔진 | Redis OSS 7.x | 앱은 Spring Data Redis(Lettuce) 기본 설정 |
| 노드 | `cache.t4g.micro` 1개, 복제본 없음 | 캐시가 날아가도 DynamoDB 값으로 다시 채우므로 고가용성 불필요 |
| 전송 중 암호화(TLS) | **끄기** (VPC 내부 접근만 허용) | 켜면 앱에 `SPRING_DATA_REDIS_SSL_ENABLED=true` 추가 필요 |
| AUTH 비밀번호 | 없음 | 쓰려면 `SPRING_DATA_REDIS_PASSWORD` 추가 |
| 보안 그룹 | 6379 포트를 **ECS 태스크 보안 그룹에서만** 허용 | |
| 서브넷 | ECS 태스크와 같은 VPC의 프라이빗 서브넷 | |

- Redis가 죽어도 예매는 계속됩니다(캐시 오류는 로그만 남기고 DynamoDB로 처리). 성능 비교를 위해 테스트 때만 켜면 됩니다.

## 4. ECS 태스크 환경 변수 (API·워커 공통)

| 환경 변수 | 값 | 필수 | 설명 |
| --- | --- | --- | --- |
| `TICKETING_STORAGE` | `dynamodb` | ✅ | **모든 태스크가 같은 값**이어야 함. memory와 섞어 띄우면 재고 규칙이 달라짐 |
| `REDIS_HOST` | ElastiCache 기본 엔드포인트 (예: `xxx.cache.amazonaws.com`) | ✅ | |
| `REDIS_PORT` | `6379` | | 기본값 6379 |
| `DYNAMODB_ENDPOINT` | **비워 두기** | | 값이 있으면 그 주소(DynamoDB Local)로 접속. ECS에서는 넣지 않음 |

- 리전은 `ap-northeast-2`로 고정(`ticketing.aws.region`). 다른 리전이면 `TICKETING_AWS_REGION`으로 바꿀 수 있습니다.
- 테이블 이름은 `TICKETING_TABLES_RESERVATIONS`, `TICKETING_TABLES_TICKETSTOCK`, `TICKETING_TABLES_STOCKDEDUCTIONS`, `TICKETING_TABLES_STOCKRESTORELOGS`로 덮어씁니다. 스프링은 환경 변수를 속성에 맞출 때 `-`를 빼고 비교하므로 `ticket-stock`은 `TICKETSTOCK`처럼 **붙여** 써야 합니다(`TICKET_STOCK`은 인식되지 않음).
- 팀 Terraform(`ASBG-Team-B-Infra`)은 테이블 이름에 `team2-ticket-` 접두어를 붙이므로, ECS에는 `stock_container_environment` 출력값(위 환경 변수 포함)을 그대로 넣으면 됩니다.
- AWS 자격 증명(액세스 키)은 **환경 변수로 넣지 않습니다.** 아래 태스크 역할로 접근합니다.

## 5. ECS 태스크 역할(IAM) 권한

정책 파일: [`infra/iam-stock-policy.json`](../infra/iam-stock-policy.json) (`<ACCOUNT_ID>`만 계정 번호로 바꾸기)

| 권한 | 쓰는 곳 |
| --- | --- |
| `dynamodb:GetItem` | 예매·재고 조회, 모든 샤드 스냅샷 읽기(`TransactGetItems`는 GetItem 권한으로 동작) |
| `dynamodb:PutItem` | 예매 접수, 차감 기록·복구 이력·재고 등록(트랜잭션 안의 Put) |
| `dynamodb:UpdateItem` | 상태 변경, 샤드 재고 차감·복구(트랜잭션 안의 Update) |
| `dynamodb:ConditionCheckItem` | 트랜잭션 조건 확인 |
| `dynamodb:Query` | 만료 대상 찾기(`status-expires_at-index`) |

- 테이블 생성·삭제(`CreateTable`, `DeleteTable`), `Scan`은 필요 없습니다.
- ElastiCache 접근은 IAM이 아니라 **보안 그룹**으로 제어합니다.
- 이 권한은 **태스크 역할(Task Role)** 에 붙입니다. 태스크 실행 역할(Execution Role, 이미지 pull·로그용)과 다릅니다.

## 6. 배포 후 확인 순서

1. 재고 등록: `POST /api/admin/stocks` (헤더 `X-User-Role: ADMIN`) → 201
2. 조회: `GET /api/admin/stocks/{ticketItemId}` → `remaining`이 등록한 수량
3. 예매 접수 → 워커 처리 → `GET /api/queue/reservations/{id}`가 `CONFIRMED`
4. CloudWatch Logs에서 `stock_deduct` 지표 로그 확인 (아래 7번)
5. **관리자 API 외부 차단 확인**: ALB에서 `/api/admin/*`이 인터넷으로 열려 있지 않은지 (지금은 `X-User-Role` 헤더만으로 권한 확인)

## 7. 지표 로그 (부하 테스트용)

재고 차감·복구마다 `stock.metrics` 로거가 **JSON 한 줄**을 남깁니다(타임스탬프 등 앞부분 없이 JSON만). ECS 로그 드라이버(awslogs)로 CloudWatch Logs에 보내면 Logs Insights가 필드를 자동으로 인식합니다.

```json
{"metric":"stock_deduct","result":"CONFIRMED","ticketItemId":"T100","quantity":1,"shards":4,"path":"single","attempts":2,"retries":1,"conflicts":1,"shardMisses":0,"snapshotReads":0,"latencyMs":12,"reservationId":"…","requestId":"…"}
{"metric":"stock_restore","result":"RESTORED","reason":"EXPIRED","ticketItemId":"T100","quantity":1,"attempts":1,"retries":0,"conflicts":0,"latencyMs":8,"reservationId":"…"}
```

| 필드 | 뜻 |
| --- | --- |
| `result` | 차감: CONFIRMED / SOLD_OUT / ALREADY_PROCESSED / RESERVATION_NOT_FOUND / RETRYABLE / ERROR, 복구: RESTORED / ALREADY_RESTORED / NOT_RESTORABLE / NOTHING_TO_RESTORE / RETRYABLE / ERROR |
| `path` | `single`(한 샤드에서 차감), `split`(여러 샤드에서 나눠 차감), `replan`(스냅샷으로 다시 계획해 한 샤드에서 차감), `none`(차감 안 함) |
| `attempts` / `retries` | DynamoDB 트랜잭션을 보낸 횟수 / 그중 첫 시도를 뺀 횟수 |
| `conflicts` | 다른 요청과 같은 아이템을 동시에 고쳐 취소된 횟수(TransactionConflict) → **핫 파티션 지표** |
| `shardMisses` | 고른 샤드에 재고가 부족해 다른 샤드로 넘어간 횟수 |
| `snapshotReads` | 모든 샤드를 스냅샷으로 다시 읽은 횟수 |
| `latencyMs` | `deduct()`/`restore()` 한 번 처리 시간 |

Logs Insights 예시 (샤드 수별 비교):

```text
fields @timestamp, result, shards, conflicts, latencyMs
| filter metric = "stock_deduct"
| stats count(*) as requests, sum(conflicts) as totalConflicts, avg(latencyMs) as avgMs, pct(latencyMs, 95) as p95Ms by shards, result
```

- 끄려면 `LOGGING_LEVEL_STOCK_METRICS=OFF`

## 8. k6 부하 테스트 (`k6/stock-load-test.js`)

배포 후 샤드 수만 바꿔 같은 조건으로 돌리고, 7번 지표로 비교합니다.

팀 k6 EC2(진입/보안 파트 Terraform이 만든 서버)에 SSM으로 접속해서 실행합니다.

```bash
# k6 서버 안에서 (TARGET_URL=http://api.ticket.internal 이 설정됨)
source /opt/k6/env.sh
# 샤드 1 / 4 / 8 (실행마다 새 티켓을 등록하므로 서로 섞이지 않음)
k6 run -e STOCK=100 -e SHARDS=1 -e RATE=200 -e DURATION=30s stock-load-test.js
k6 run -e STOCK=100 -e SHARDS=4 -e RATE=200 -e DURATION=30s stock-load-test.js
k6 run -e STOCK=100 -e SHARDS=8 -e RATE=200 -e DURATION=30s stock-load-test.js
```

- 경로: k6 → `api.ticket.internal`(Route 53 내부 도메인) → WAF(k6 사설 IP는 요청 제한 예외) → Internal ALB(`/api/*`) → ECS
- 로컬에서 돌릴 때는 `-e TARGET_URL=http://localhost:8080`

| 단계 | 하는 일 |
| --- | --- |
| setup | `POST /api/admin/stocks`로 새 티켓 재고 등록 (`X-User-Role: ADMIN`) |
| 각 요청 | 예매 접수 → 202면 0.5초 간격으로 상태 조회(최대 약 15초) → CONFIRMED / SOLD_OUT 집계 |
| teardown | 남은 재고를 조회해 "판매 수량 ≤ 재고, 남은 재고 ≥ 0" 확인 |

| k6 결과 지표 | 뜻 |
| --- | --- |
| `reservations_confirmed` | 재고 차감 성공 수. **재고보다 크면 테스트 실패**(초과 판매) |
| `reservations_rejected_soldout` | 매진 플래그로 API에서 바로 거절된 수 (409) |
| `reservations_soldout` | 워커까지 가서 매진 처리된 수 |
| `reservations_still_pending` | 15초 안에 처리되지 않은 수 (워커 처리량 부족 신호) |
| `reservation_end_to_end_ms` | 접수부터 결과가 나올 때까지 걸린 시간 |

- ALB가 Internal이라 관리자 API(`/api/admin/*`)는 인터넷에 노출되지 않고, setup·teardown의 재고 등록·조회는 VPC 안의 k6 서버에서 그대로 동작합니다.
- 요청이 많을수록 DynamoDB 요청 요금이 늘어납니다(온디맨드). 100만 건 쓰기 ≈ 1.4달러 수준이라 이 정도 테스트는 소액이지만, ElastiCache는 켜 둔 시간만큼 나가므로 끝나면 꼭 삭제하세요.
