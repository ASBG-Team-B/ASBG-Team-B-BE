# ASBG_Final_Project_Team02
교내 동아리 티켓팅 시뮬레이터 + 트래픽 분석 AWS 기반 프로젝트

1. 폴더 구조
작업 폴더(예: ticket-ecs-sqs-work 또는 루트) 아래에 아래처럼 하위 폴더를 만듭니다.

Plaintext
ecs-sqs/
 ├── dto/
 │    └── ReservationQueueMessage.java
 ├── sqs/
 │    └── SqsQueueClient.java
 ├── api/
 │    └── ReservationApiController.java
 └── worker/
      └── ReservationSqsWorker.java
