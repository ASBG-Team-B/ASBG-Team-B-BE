# ECS 배포 가이드 (초안)

> 인프라 반영(`terraform apply`) 전에 미리 정리한 초안입니다. ⬜ 표시는 아직 확정되지 않은 항목입니다.
> DynamoDB·Redis 환경 변수의 자세한 설명은 `stock-deploy.md`를 참고합니다.

## 1. 구성
API와 워커는 **같은 이미지**를 쓰고 환경 변수로 구분합니다.
- API: Internal ALB(80) → ECS(8080), 헬스체크 `GET /health`
- 워커: ALB 없이 SQS에서 메시지를 받아 처리

## 2. 환경 변수

### 공통 (API·워커)
| 이름 | 값 | 비고 |
|---|---|---|
| `TICKETING_STORAGE` | `dynamodb` | |
| `TICKETING_TABLES_RESERVATIONS` · `_TICKETSTOCK` · `_STOCKDEDUCTIONS` · `_STOCKRESTORELOGS` | Terraform 출력 `stock_container_environment` 그대로 | 인프라 PR 머지 후 |
| `REDIS_HOST` · `REDIS_PORT` | `redis.ticket.internal` · `6379` | `enable_redis=true`일 때만 |
| `DYNAMODB_ENDPOINT` | 넣지 않음 | 비우면 실제 AWS 사용 |
| `AWS_REGION` | 넣지 않음 | 앱이 `ticketing.aws.region=ap-northeast-2`로 정함 |
| SQS 큐 URL | ⬜ 변수 이름 확정 필요 | 코드 연동 후 |
| Swagger 관련 | ⬜ 확정 필요 | |

### 서비스별
| 이름 | API | 워커 |
|---|---|---|
| `TICKETING_METRICS_SERVICE` | `api` | `worker` |
| `TICKETING_EXPIRY_ENABLED` | 넣지 않음(기본 꺼짐) | `true` |

## 3. IAM (태스크 역할, 실행 역할 아님)
- DynamoDB: Terraform 출력 `stock_dynamodb_policy_arn`
- API: SQS `SendMessage`
- 워커: SQS `ReceiveMessage`, `DeleteMessage`, `ChangeMessageVisibility`, `GetQueueAttributes`
- ⬜ 큐 ARN은 인프라 반영 후 확정

## 4. 네트워크
- ALB → ECS(app_port 8080)
- ECS → Redis(6379): 워커용 보안 그룹이 생기면 `redis_client_sg_ids`에 추가
- DynamoDB: Gateway 엔드포인트 사용
- SQS: 프라이빗 서브넷에서는 NAT 또는 Interface 엔드포인트가 필요합니다 (NAT를 끄면 SQS 접속 불가) ⬜

## 5. 헬스체크
- ALB 대상 그룹: `GET /health`, 10초 간격, `200` 기대
- 앱 응답: `{"status":"UP"}` (DB·Redis는 확인하지 않음) ⬜ HealthController 머지 확인

## 6. run_id 전파 (로그 파이프라인용)
k6 `X-Run-Id` 헤더 → API(MDC `run_id`) → SQS 메시지 속성 `run_id` → 워커(MDC `run_id`). 값이 없으면 `none`.

## 7. 검증 체크리스트
- [ ] `terraform apply` 완료 (network, entry, reservation)
- [ ] API·워커 태스크 `RUNNING`, ALB 헬스체크 통과
- [ ] 재고 등록: 관리자 API(`/api/admin/stocks`, 임시 헤더 `X-User-Role: ADMIN`)
- [ ] `X-Run-Id` 포함 예매 1건 → SQS 발행 → 워커 소비 → DynamoDB 저장·Redis 반영
- [ ] 로그에 `run_id`, `service` 필드 확인 (CloudWatch Logs Insights)
- [ ] 만료: 워커에서만 동작(PR #28 머지 후), 결제 기한 후 10~12분 안에 `EXPIRED` 및 재고 복구 로그 확인 (첫 점검은 앱 시작 30초 후, 이후 1분 주기)
- [ ] 테스트 후 `enable_redis=false` 또는 `terraform destroy`로 비용 정리