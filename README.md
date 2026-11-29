# ASBG_Final_Project_Team02
교내 동아리 티켓팅 시뮬레이터 + 트래픽 분석 AWS 기반 프로젝트

# ECS API · Worker 분리 및 SQS 예매 요청 큐 모듈 (`ecs-sqs`)

> **담당:** 이수아 (ECS API / Worker 분리 및 SQS 예매 요청 큐)  
> **작업 브랜치:** `feat/ecs-sqs-worker`

---

## 1. 아키텍처 개요

트래픽 집중 시 요청 접수(API)와 실제 예매 처리(Worker)의 부하를 격리하기 위해 **외부 메시지 큐(Amazon SQS)**를 두고 역할을 분리한 구조입니다.

```text
[Client] ──(POST)──> [ECS API] ──(SendMessage)──> [Amazon SQS] ──(ReceiveMessage)──> [ECS Worker]
```

2. 폴더 구조
Plaintext
ecs-sqs/
 ├── README.md                        # 모듈 구조 및 컨벤션 안내
 ├── dto/
 │    └── ReservationQueueMessage.java # API ↔ SQS ↔ Worker 간 전달 메시지 모델
 ├── sqs/
 │    └── SqsQueueClient.java          # AWS SDK SqsClient 래퍼 (발행 · 폴링 · 삭제)
 ├── api/
 │    └── ReservationApiController.java # 예매 접수 REST API 컨트롤러
 └── worker/
      └── ReservationSqsWorker.java     # SQS 메시지 소비 및 워커 실행 루프
3. 개발 및 네이밍 규칙
팀 프로젝트 병합 시 충돌을 방지하고 역할을 명확히 구분하기 위해 아래 규칙을 따릅니다.

클래스 및 DTO 네이밍

파일명·클래스명에 작성자 이름을 넣지 않고 도메인(Reservation) + 역할 접미사(Request, Response, Message, Controller, Worker)로 표기합니다.

API 요청 DTO(*Request)와 큐 전달 DTO(*Message)는 목적에 따라 분리합니다.

패키지 분리 원칙

팀 메인 프로젝트에 병합되기 전까지는 ecs-sqs/ 디렉토리 및 feat/ecs-sqs-worker 브랜치 내에서만 독립 작성합니다.

병합 시 팀 루트 패키지(com.xxx...) 확정 후 각 클래스 상단의 package 선언부만 일괄 변경합니다.

메시지 처리 및 예외 규칙

정상 처리: Worker에서 비즈니스 로직이 예외 없이 완료된 경우에만 deleteMessage를 호출해 큐에서 제거합니다.

실패 처리: 예외 발생 시 메시지를 삭제하지 않고 유지하여 SQS 가시성 타임아웃(Visibility Timeout) 경과 후 재시도 또는 DLQ로 이동하도록 합니다.

환경 변수 분리

queueUrl, AWS 리전 등 인프라 설정값은 코드에 하드코딩하지 않고 환경 변수 또는 application.yml로 주입받습니다.
