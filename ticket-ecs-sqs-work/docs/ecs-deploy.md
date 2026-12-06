# ECS 배포 가이드

> `feat/sqs-integration`(#36) 및 `feat/ecs-services`(#4) 기준으로 정리한 배포·검증 가이드입니다. ⬜ 표시는 아직 확정되지 않았거나 배포·검증 시점 확인이 필요한 항목입니다.
> DynamoDB·Redis 환경 변수의 자세한 설명은 `stock-deploy.md`를 참고합니다.

## 1. 구성
API와 워커는 **같은 이미지**를 쓰고 환경 변수로 구분합니다.
- API: Internal ALB(80) → ECS(8080), 헬스체크 `GET /health`
- 워커: ALB 없이 SQS에서 메시지를 받아 처리
- `TICKETING_SQS_RESERVATION_QUEUE_URL`이 있으면 실제 SQS를 쓰고, 비어 있으면 인메모리 큐(로컬)로 동작합니다. 워커의 SQS 소비는 `TICKETING_WORKER_ENABLED=true`인 태스크에서만 켜집니다.

## 2. 환경 변수

### 공통 (API·워커)
| 이름 | 값 | 비고 |
|---|---|---|
| `TICKETING_STORAGE` | `dynamodb` | |
| `TICKETING_TABLES_RESERVATIONS` · `_TICKETSTOCK` · `_STOCKDEDUCTIONS` · `_STOCKRESTORELOGS` | Terraform 출력 `stock_container_environment` 그대로 | 인프라 반영 후 |
| `TICKETING_SQS_RESERVATION_QUEUE_URL` | SQS 메인 큐 URL | #36 기준 |
| `REDIS_HOST` · `REDIS_PORT` | `redis.ticket.internal` · `6379` | `enable_redis=true`일 때만 (`create_redis_dns_record=false`일 때는 노드 주소 사용) |
| `DYNAMODB_ENDPOINT` | 넣지 않음 | 비우면 실제 AWS 사용 |
| `AWS_REGION` | 넣지 않음 | 앱이 `ticketing.aws.region=ap-northeast-2`로 정함 |
| Swagger 관련 | 별도 환경 변수 없음 | `application.properties` 기준 별도 환경 변수 없음 |

### 서비스별
| 이름 | API | 워커 |
|---|---|---|
| `TICKETING_METRICS_SERVICE` | `api` | `worker` |
| `TICKETING_EXPIRY_ENABLED` | 넣지 않음(기본 꺼짐) | `true` |
| `TICKETING_WORKER_ENABLED` | 넣지 않음(기본 꺼짐) | `true` |
| `TICKETING_SQS_RESERVATION_DLQ_URL` | 넣지 않음 | SQS DLQ URL |
| `TICKETING_SQS_DLQ_CONSUMER_ENABLED` | 넣지 않음 | 넣지 않음(기본 꺼짐) |

## 3. IAM (태스크 역할, 실행 역할 아님)
- DynamoDB: Terraform 출력 `stock_dynamodb_policy_arn`
- API: SQS `SendMessage` (메인 큐)
- 워커: 메인 큐 `ReceiveMessage`, `DeleteMessage`, `ChangeMessageVisibility`, `GetQueueAttributes` / DLQ `ReceiveMessage`, `DeleteMessage`
- 정책 연결은 `ecs.tf`가 `sqs_api_policy_arn`, `sqs_worker_policy_arn`을 태스크 역할에 붙입니다.

## 4. 네트워크
- ALB → ECS(app_port 8080, 헬스체크 유예 `health_check_grace_period_seconds = 150`)
- 워커는 전용 보안 그룹(`ecs_worker_sg_id`)을 쓰고, `enable_redis=true`일 때 Redis(6379) 접근 규칙(`aws_vpc_security_group_ingress_rule`)은 `ecs.tf`가 추가합니다.
- DynamoDB: Gateway 엔드포인트 사용
- SQS 및 ECR pull: 프라이빗 서브넷에서는 `enable_nat_gateway=true`(또는 Interface 엔드포인트) 필요 — NAT 없이 태스크를 띄우면 ECR pull·SQS 호출 실패

## 5. 헬스체크
- ALB 대상 그룹: `GET /health`, 10초 간격, `200` 기대
- 앱 응답: `{"status":"UP"}` (DB·Redis는 확인하지 않음)

## 6. runId 전파 (로그 파이프라인용)
k6 `X-Run-Id` 헤더 → API(MDC `runId`) → SQS 메시지 속성 `run_id` → 워커(MDC `runId`). 로그 필드 이름은 `run_id`입니다. 값이 없으면 `none`.

## 7. 검증 체크리스트
- [ ] `./gradlew bootJar` 후 고정 태그로 Docker 이미지 빌드 및 ECR push (`linux/amd64`)
- [ ] `enable_nat_gateway=true`(필요 시 `enable_redis=true`) 및 `container_image` 반영 후 `terraform apply` 완료 (`network`, `entry`, `reservation`)
- [ ] API·워커 태스크 `RUNNING`, ALB 헬스체크 통과
- [ ] 재고 등록: 관리자 API(`/api/admin/stocks`, 임시 헤더 `X-User-Role: ADMIN`)
- [ ] `X-Run-Id` 포함 예매 1건 → SQS 발행 → 워커 소비 → DynamoDB 저장·Redis 반영
- [ ] 로그에 `run_id`, `service` 필드 확인 (CloudWatch Logs Insights)
- [ ] 실패·DLQ 이동 확인: 실패 케이스 발생 시 재시도 후 DLQ 메시지 적재 여부 확인
- [ ] 만료: 워커에서만 동작(PR #28 머지 후), 결제 기한 후 10~12분 안에 `EXPIRED` 및 재고 복구 로그 확인 (첫 점검은 앱 시작 30초 후, 이후 1분 주기)
- [ ] 테스트 종료 후 서비스 축소(`0`) 또는 `terraform destroy` 및 `enable_nat_gateway=false`·`enable_redis=false`로 비용 정리