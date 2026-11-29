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
