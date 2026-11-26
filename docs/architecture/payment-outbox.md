# 결제 Outbox

비동기 결제 요청은 결제 정보와 Outbox 이벤트를 한 트랜잭션에 저장한다. HTTP 202는 DB에 접수됐다는 의미이며 발행과 결제 처리는 이후에 진행된다.

## 실행과 트랜잭션

- `PaymentOutboxWriter.append`: 요청 트랜잭션에 반드시 참여한다(MANDATORY).
- `PaymentOutboxScheduler`: 500ms마다 전용 Executor에 작업을 제출한다.
- 기본 워커 4개가 대기 큐 없이 동작한다. 워커가 실행된 뒤 이벤트를 선점하므로 작업 제출이 거절돼도 이벤트는 대기 상태로 남는다.
- `PaymentOutboxStateService`: 선점과 결과 기록을 별도 트랜잭션(REQUIRES_NEW)으로 수행한다.
- RabbitMQ 호출 중에는 DB 트랜잭션을 유지하지 않는다. Worker가 confirm을 최대 5초 기다린다.
- ACK이며 반환 메시지가 없을 때만 PUBLISHED로 기록한다. 메시지는 persistent, 큐는 durable이다.

| 식별자 | 변경 시점 | 용도 |
| --- | --- | --- |
| `eventId` | 이벤트 생성 시 발급, 재발행 시 유지 | 동일 이벤트 추적 |
| `attemptId` | 결제 생성 또는 실패한 결제 재시도 시 발급 | 이전 결제 시도의 메시지 구분 |
| `claimToken` | 워커가 선점할 때마다 갱신 | 현재 선점한 워커만 발행 결과 기록 |

소비자는 결제 행을 잠근 뒤 현재 `attemptId`와 일치하고 상태가 `PENDING`인 요청만 처리한다.

## 실패와 복구

- **발행 성공** — `READY → PROCESSING → PUBLISHED` 순으로 전환한다.
- **발행 실패** — `READY`로 돌리고 `available_at` 이후 재시도한다. 대기 시간은 1초부터 최대 60초까지 지수적으로 늘리고 각 구간의 80~100%에서 무작위로 정한다.
- **선점 만료** — 워커가 중단되거나 발행 결과를 저장하지 못하면 선점 만료 시점(기본 60초)부터 회수할 수 있다. 선점 횟수는 유지하며, 중복 전달은 소비자가 걸러낸다.
- **재시도 한도 도달** — 10번째 선점에서 실패하거나 선점이 만료되면 이벤트를 `PARKED`로 보존한다. 결제 상태는 변경하지 않는다.

연결, 채널 확보, 채널 RPC의 대기 한도는 각각 5초다. 발행 확인 대기 시간은 전체 발행 시간과 구분한다. 종료 시 새 작업 제출을 멈추고 워커를 최대 30초 기다린다.

## 실행 제어

`ticketing.scheduler.enabled` 또는 `ticketing.payment.outbox.enabled`를 `false`로 설정하고 재시작하면 자동 발행을 중단한다. 이후 접수한 이벤트는 `READY`로 남는다. 테스트와 부하 테스트에서는 자동 발행을 끈다.

## 상태 확인

```sql
SELECT status, COUNT(*) FROM payment_outbox GROUP BY status;

SELECT event_id, payment_id, attempt_id, attempt_count, available_at, last_error
FROM payment_outbox
WHERE status IN ('READY', 'PARKED')
ORDER BY available_at, id LIMIT 100;

SELECT event_id, payment_id, attempt_id, locked_until
FROM payment_outbox
WHERE status = 'PROCESSING' AND locked_until <= CURRENT_TIMESTAMP(6)
ORDER BY locked_until, id LIMIT 100;
```

로그는 eventId, paymentId, attemptId로 추적한다. PARKED 전환은 ERROR로 기록한다.

## PARKED 재처리

원인을 해결한 뒤 대상 이벤트를 확인하고 아래 SQL의 UUID를 해당 event_id로 치환해 실행한다.
eventId, attemptId, payload는 변경하지 않는다. 이미 완료된 결제나 이전 시도는 소비자가 무시한다.
예약이 만료됐다면 재발행해도 기존 정책상 결제를 완료할 수 없다.

```sql
UPDATE payment_outbox
SET status = 'READY', attempt_count = 0, available_at = CURRENT_TIMESTAMP(6),
    claim_token = NULL, locked_until = NULL, last_error = NULL,
    updated_at = CURRENT_TIMESTAMP(6)
WHERE event_id = 'REPLACE_WITH_EVENT_UUID' AND status = 'PARKED';
```

## 검증

MariaDB와 RabbitMQ Testcontainers에서 Relay를 직접 호출해 저장 원자성, 선점 경쟁과 토큰 교체, 중복 소비, 라우팅 실패를 검증한다.

전체 테스트는 저장소 루트에서 `bash ./gradlew test`로 실행한다.
