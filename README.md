# Ticketing — 대기열 기반 콘서트 예매 시스템

예매 오픈 시점의 요청을 Redis 대기열로 제어하고, 좌석 선점부터 예약·결제·만료 복구까지 구현한 백엔드 프로젝트입니다.
부하 테스트로 좌석 선점 경쟁과 서버 병목을 분석하고, 결제 요청이 유실되지 않도록 Transactional Outbox를 적용했습니다.

## 핵심 구현

| 주제 | 구현 내용 |
| --- | --- |
| 대기열 | Redis Sorted Set과 Lua 스크립트로 waiting/active 상태를 관리하고, active 사용자만 예약 진입 허용 |
| 좌석 정합성 | Redisson 분산락 경로에서 DB 조건부 갱신으로 예약 가능한 좌석만 선점. 비관적 락 전략도 비교 가능 |
| 빠른 실패 | 이미 선점된 좌석은 Redis 예약 불가 캐시로 걸러내고, 락 획득 대기 시간을 제한 |
| 결제·만료 복구 | 동기 결제 및 RabbitMQ 비동기 결제 지원. 예약 만료 시 미결제 예약과 좌석 복구 |
| 결제 이벤트 전달 | 결제와 발행 요청을 같은 트랜잭션에 저장하고, 발행 실패 시 재시도. 동일 결제 시도의 중복 처리 방지 |
| Outbox 선점 경합 | 실행 계획과 InnoDB 잠금 대기를 대조해 데드락 원인을 찾고, 선점 UPDATE의 검색 경로를 기본 키로 변경 |
| 인프라·배포 | 로컬 MariaDB/MaxScale·Redis Sentinel HA 구성과 GitHub Actions·Nginx 기반 로컬 Blue/Green 배포 구성 |

## 검증 결과

| 검증 항목 | 조건 | 결과 |
| --- | --- | --- |
| 좌석 경합 응답 지연 | 동일 좌석에 300명 요청, 예약 불가 캐시·락 대기 시간 조정 | 예약 응답 p95 **2,053ms → 637ms**, 약 **69% 감소** |
| 중복 예약 방어 | 인기 좌석 500석에 2분간 18,000건 요청 | 예약 성공 **500건**, 중복 예약 **0건** |
| 결제 Outbox 선점 | 발행 대기 이벤트 1건에 워커 8개가 동시에 선점 시도, 변경 전후 각 10회 | 누적 데드락 **25건 → 0건**. 변경 후 10회 모두 워커 1개만 선점하고 나머지는 정상 종료 |

Outbox 수치는 `ticketing-lab`에서 MariaDB 10.6.24로 측정한 결과입니다. [실험 조건과 재현 방법](./docs/testing/payment-outbox-claim-review.md)

## 기술 스택

| 영역 | 기술 |
| --- | --- |
| 애플리케이션 | Java 17, Spring Boot 3.5.8, Spring Security, Spring Session |
| 데이터·동시성 | MyBatis, MariaDB, Redis 7, Redisson, ShedLock |
| 메시징 | RabbitMQ 3.13 |
| 실행·배포 | Docker Compose, GitHub Actions, GHCR, Nginx |
| 테스트·관측 | JUnit 5, Testcontainers, k6, Actuator, MariaDB slow query log |

## 서비스 흐름

```mermaid
flowchart LR
    A[로그인] --> B[대기열 진입]
    B --> C[active 상태 획득]
    C --> D[좌석 선점 · PENDING 예약]
    D --> E[동기 또는 비동기 결제]
    E --> F[예약 확정]
    D --> G[미결제 만료 · 좌석 해제]
```

요청 경로는 [대기열 API](./src/main/java/com/ticketing/api/queue/controller/QueueController.java) · [예약 API](./src/main/java/com/ticketing/api/reservation/controller/ReservationController.java) · [결제 API](./src/main/java/com/ticketing/api/payment/controller/PaymentController.java)에서 확인할 수 있습니다.

## 비동기 결제 흐름

결제 저장 직후 서버가 멈춰도 발행할 메시지가 DB에 남도록 결제와 Outbox 이벤트를 한 트랜잭션으로 저장합니다.

```mermaid
flowchart TD
    A["비동기 결제 요청"] --> B["결제와 Outbox 이벤트 저장"]
    B -->|커밋| C["HTTP 202 접수 완료"]
    B -->|커밋 후| D["워커가 이벤트 선점"]
    D --> E["RabbitMQ 발행"]
    E -->|ACK · 반송 없음| F["발행 완료 기록"]
    E -->|실패 · 횟수 남음| G["재시도 대기"]
    E -->|실패 · 한도 도달| K["자동 재시도 중단"]
    G -->|재시도 시각 도달| D
    E -->|메시지 전달| H["소비자가 결제 시도 ID와 상태 확인"]
    H -->|현재 시도 · 결제 대기| I["예약과 좌석 검증 후 결제 처리"]
    H -->|이전 시도 또는 이미 처리됨| J["무시"]
```

워커는 DB 트랜잭션을 끝낸 뒤 RabbitMQ에 메시지를 보냅니다. 발행 후 DB에 결과를 기록하지 못하면 같은 메시지가 다시 전달될 수 있습니다. 소비자는 결제 시도 ID와 상태를 확인해 중복 처리를 막습니다. [재시도 정책과 장애 복구 절차](./docs/architecture/payment-outbox.md)

## 기술 문서

### 핵심 문제 해결

| 주제 | 상세 문서 |
| --- | --- |
| 좌석 정합성 | [Redisson 분산락과 DB 조건부 갱신으로 좌석 중복 예약 방어하기](./docs/architecture/seat-consistency.md) |
| 병목 분석 | [예약 부하테스트로 Tomcat·Hikari 병목 분석하기](./docs/performance/reservation-baseline.md) |
| 좌석 경합 | [좌석 경합을 분석하고 빠른 실패로 예약 지연 줄이기](./docs/performance/reservation-fast-fail.md) |
| 비동기 결제 | [결제 Outbox를 코드로 옮기기 — 트랜잭션, 선점 토큰, 재발행 설계](https://velog.io/@finebears/결제-Outbox를-코드로-옮기기-트랜잭션-선점-토큰-재발행-설계) |
| 데드락 해결 | [ID로 한 건을 UPDATE하는데 왜 교착이 났을까? — Outbox 선점 SQL 분석](https://velog.io/@finebears/ID로-한-건을-UPDATE하는데-왜-교착이-났을까-Outbox-선점-SQL-분석) |
| 배포·롤백 | [GitHub Actions와 Nginx로 로컬 자동 배포·롤백 구성하기](./docs/operations/deployment.md) |

### 관련 개념과 HA 구성

| 주제                | 상세 문서 |
|-------------------| --- |
| Redisson Watchdog | [Redisson WatchDog는 긴 작업 동안 락 TTL을 어떻게 지킬까](https://velog.io/@finebears/d-s9n93td7) |
| DB 락              | [Gap Lock과 Next-Key Lock](https://velog.io/@finebears/Gap-Lock%EA%B3%BC-Next-Key-Lock) |
| MariaDB HA        | [MariaDB를 3대로 늘리면 Primary 장애에도 예약을 계속 받을 수 있을까](https://velog.io/@finebears/MariaDB%EB%A5%BC-3%EB%8C%80%EB%A1%9C-%EB%8A%98%EB%A6%AC%EB%A9%B4-Primary-%EC%9E%A5%EC%95%A0%EC%97%90%EB%8F%84-%EC%98%88%EC%95%BD%EC%9D%84-%EA%B3%84%EC%86%8D-%EB%B0%9B%EC%9D%84-%EC%88%98-%EC%9E%88%EC%9D%84%EA%B9%8C) |
| Redis HA          | [Redis를 3대로 늘리면 예약 서비스의 장애도 해결될까](https://velog.io/@finebears/Redis%EB%A5%BC-3%EB%8C%80%EB%A1%9C-%EB%8A%98%EB%A6%AC%EB%A9%B4-%EC%98%88%EC%95%BD-%EC%84%9C%EB%B9%84%EC%8A%A4%EC%9D%98-%EC%9E%A5%EC%95%A0%EB%8F%84-%ED%95%B4%EA%B2%B0%EB%90%A0%EA%B9%8C) |
| 트랜잭션 이벤트          | [publishEvent() 이후 @TransactionalEventListener(AFTER_COMMIT)는 실제로 언제 실행될까](https://velog.io/@finebears/publishEvent-%EC%9D%B4%ED%9B%84-TransactionalEventListenerAFTERCOMMIT%EB%8A%94-%EC%8B%A4%EC%A0%9C%EB%A1%9C-%EC%96%B8%EC%A0%9C-%EC%8B%A4%ED%96%89%EB%90%A0%EA%B9%8C)<br/>[@TransactionalEventListener(AFTER_COMMIT)만으로 메시지 정합성을 보장할 수 있을까](https://velog.io/@finebears/TransactionalEventListenerAFTERCOMMIT%EB%A7%8C%EC%9C%BC%EB%A1%9C-%EB%A9%94%EC%8B%9C%EC%A7%80-%EC%A0%95%ED%95%A9%EC%84%B1%EC%9D%84-%EB%B3%B4%EC%9E%A5%ED%95%A0-%EC%88%98-%EC%9E%88%EC%9D%84%EA%B9%8C) |

## 로컬 실행

새 DB는 Compose가 초기화합니다. **기존 DB 볼륨을 사용하는 경우** 먼저 [결제 스키마 전환 절차](./docs/architecture/payment-outbox.md#기존-db-전환)를 확인하세요. 기존 큐 메시지는 새 이벤트 형식과 호환되지 않습니다.

저장소 루트에서 실행합니다.

```bash
docker compose up -d --build
```

### 결제 테스트

Java 17과 Docker가 필요합니다. 일반 테스트에서는 자동 발행을 끄고 테스트가 직접 발행과 소비를 제어합니다.

```bash
./gradlew test --tests '*Payment*' --tests '*ReservationExpirationServiceIntegrationTest'
```
