# Ticketing — 대기열 기반 콘서트 예매 시스템

Redis 대기열로 예매 요청을 조절하고, 좌석 선점부터 결제와 미결제 예약 만료까지 처리합니다. 부하 테스트로 예약 지연의 원인을 분석하고, 비동기 결제에 Transactional Outbox를 적용했습니다.

## 핵심 구현

| 영역 | 구현 내용 |
| --- | --- |
| 대기열 | Redis Sorted Set과 Lua로 회차별 대기 순서와 입장 권한 관리 |
| 좌석 선점 | Redis 예약 불가 캐시, Redisson 분산락, MariaDB 조건부 갱신 |
| 결제·만료 | 동기 결제와 RabbitMQ 비동기 결제 지원, 미결제 예약 만료 시 좌석 해제 |
| 결제 이벤트 | Outbox 발행 재시도와 결제 시도 ID를 이용한 중복 처리 방지 |
| 인프라 | MariaDB·MaxScale, Redis Sentinel, GitHub Actions와 Nginx 기반 Blue/Green 배포 |

## 검증 결과

| 검증 항목 | 조건 | 결과 |
| --- | --- | --- |
| 좌석 경합 응답 지연 | 동일 좌석에 300명 요청, 예약 불가 캐시·락 대기 시간 조정 | 예약 응답 p95 **2,053ms → 637ms**, 약 **69% 감소** |
| 중복 예약 방어 | 인기 좌석 500석에 2분간 18,000건 요청 | 예약 성공 **500건**, 중복 예약 **0건** |
| Outbox 선점 경합 | 이벤트 1건에 워커 8개, 변경 전후 각 10회 | 선점 UPDATE에 기본 키 인덱스 지정 후 누적 데드락 **25건 → 0건** |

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

## 좌석 예약 구조

Redis에서 이미 선점된 좌석을 걸러내고, Redisson 분산락으로 같은 좌석에 대한 요청을 한 번에 하나씩 처리합니다.

```mermaid
flowchart TD
    A["회차별 입장 권한 확인"] -->|통과| B{"Redis에 예약 불가 표시가 있나?"}
    B -->|있음| C["400 · 예약 불가"]
    B -->|없음| D{"Redisson 좌석 락 획득"}
    D -->|200ms 내 획득 실패| E["429 · 재시도 안내"]
    D -->|획득| F{"MariaDB 좌석 조건부 갱신"}
    F -->|0건| G["롤백 후 락 해제 · 예약 거절"]
    F -->|1건| H["예약 저장 후 커밋"]
    H --> I["락 해제 후 Redis에 예약 불가 표시"]
```

**최종 선점 여부는 MariaDB에서 결정합니다.** 해당 회차의 좌석이 `AVAILABLE`이고 공연 시작 전일 때만 선점합니다. 예약 저장에 실패하면 같은 트랜잭션에서 좌석 변경도 롤백합니다.

## 비동기 결제 흐름

결제와 Outbox 이벤트를 한 트랜잭션에 저장합니다. 커밋 후 워커가 메시지를 발행하므로 요청을 처리한 서버가 중단돼도 발행할 내역이 남습니다.

```mermaid
flowchart TD
    A["비동기 결제 요청"] --> B["결제와 Outbox 저장"]
    B -->|커밋| C["HTTP 202 · 접수 완료"]
    B -->|커밋 후| D["워커가 이벤트 선점"]
    D --> E["RabbitMQ 발행"]
    E -->|재시도 가능| F["재시도 대기"]
    F -->|재시도 시각 도달| D
    E -->|실패 한도 도달| I["발행 보류"]
    E -->|메시지 전달| G["소비자가 결제 시도 ID와 상태 확인"]
    G -->|현재 시도 · 결제 대기| H["예약과 좌석 검증 후 결제 처리"]
```

발행 결과를 DB에 기록하지 못하면 같은 메시지가 재전달될 수 있습니다. 소비자는 이미 처리한 결제와 이전 결제 시도의 메시지를 무시합니다.

## 기술 문서

| 주제 | 상세 문서 |
| --- | --- |
| 좌석 정합성 | [분산락과 DB 조건부 갱신](./docs/architecture/seat-consistency.md) |
| 예약 처리량 | [Tomcat·HikariCP 병목 분석](./docs/performance/reservation-baseline.md) |
| 좌석 경합 | [예약 불가 캐시와 락 대기 시간 비교](./docs/performance/reservation-fast-fail.md) |
| 비동기 결제 | [Outbox 설계와 장애 복구](./docs/architecture/payment-outbox.md) · [BLOG](https://velog.io/@finebears/결제-Outbox를-코드로-옮기기-트랜잭션-선점-토큰-재발행-설계) |
| Outbox 데드락 | [선점 SQL 분석과 재현 절차](./docs/testing/payment-outbox-claim-review.md) · [BLOG](https://velog.io/@finebears/ID로-한-건을-UPDATE하는데-왜-교착이-났을까-Outbox-선점-SQL-분석) |
| 배포·롤백 | [GitHub Actions와 Nginx 구성](./docs/operations/deployment.md) |
| 부하 테스트 | [k6 실행 가이드](./loadtest/README.md) |

<details>
<summary>관련 개념과 고가용성 구성</summary>

| 주제                | 상세 문서 |
|-------------------| --- |
| Redisson Watchdog | [Redisson WatchDog는 긴 작업 동안 락 TTL을 어떻게 지킬까](https://velog.io/@finebears/d-s9n93td7) |
| DB 락              | [Gap Lock과 Next-Key Lock](https://velog.io/@finebears/Gap-Lock%EA%B3%BC-Next-Key-Lock) |
| MariaDB HA        | [MariaDB를 3대로 늘리면 Primary 장애에도 예약을 계속 받을 수 있을까](https://velog.io/@finebears/MariaDB%EB%A5%BC-3%EB%8C%80%EB%A1%9C-%EB%8A%98%EB%A6%AC%EB%A9%B4-Primary-%EC%9E%A5%EC%95%A0%EC%97%90%EB%8F%84-%EC%98%88%EC%95%BD%EC%9D%84-%EA%B3%84%EC%86%8D-%EB%B0%9B%EC%9D%84-%EC%88%98-%EC%9E%88%EC%9D%84%EA%B9%8C) |
| Redis HA          | [Redis를 3대로 늘리면 예약 서비스의 장애도 해결될까](https://velog.io/@finebears/Redis%EB%A5%BC-3%EB%8C%80%EB%A1%9C-%EB%8A%98%EB%A6%AC%EB%A9%B4-%EC%98%88%EC%95%BD-%EC%84%9C%EB%B9%84%EC%8A%A4%EC%9D%98-%EC%9E%A5%EC%95%A0%EB%8F%84-%ED%95%B4%EA%B2%B0%EB%90%A0%EA%B9%8C) |
| 트랜잭션 이벤트          | [publishEvent() 이후 @TransactionalEventListener(AFTER_COMMIT)는 실제로 언제 실행될까](https://velog.io/@finebears/publishEvent-%EC%9D%B4%ED%9B%84-TransactionalEventListenerAFTERCOMMIT%EB%8A%94-%EC%8B%A4%EC%A0%9C%EB%A1%9C-%EC%96%B8%EC%A0%9C-%EC%8B%A4%ED%96%89%EB%90%A0%EA%B9%8C)<br/>[@TransactionalEventListener(AFTER_COMMIT)만으로 메시지 정합성을 보장할 수 있을까](https://velog.io/@finebears/TransactionalEventListenerAFTERCOMMIT%EB%A7%8C%EC%9C%BC%EB%A1%9C-%EB%A9%94%EC%8B%9C%EC%A7%80-%EC%A0%95%ED%95%A9%EC%84%B1%EC%9D%84-%EB%B3%B4%EC%9E%A5%ED%95%A0-%EC%88%98-%EC%9E%88%EC%9D%84%EA%B9%8C) |

</details>

## 로컬 실행

저장소 루트에서 다음 명령을 실행합니다.

```bash
docker compose up -d --build
```
