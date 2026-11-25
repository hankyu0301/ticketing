# Redisson 분산락과 DB 조건부 갱신으로 좌석 중복 예약 방어하기

좌석별 Redisson 분산락으로 경합을 조정하고, MariaDB에서 좌석을 변경할 때 선점 조건을 다시 검사한다.

## 같은 좌석을 조회한 두 요청

두 요청이 각각 읽은 좌석의 상태가 모두 `AVAILABLE`이면 [Seat.reserve()](../../src/main/java/com/ticketing/domain/seat/model/Seat.java)의 검사를 둘 다 통과할 수 있다.

| 순서 | 요청 A | 요청 B |
| --- | --- | --- |
| 1 | 좌석을 조회하고 `AVAILABLE` 확인 | |
| 2 | | 같은 좌석을 조회하고 `AVAILABLE` 확인 |
| 3 | 자기 객체를 `TEMPORARY`로 변경 | |
| 4 | | 자기 객체를 `TEMPORARY`로 변경 |

이후 좌석 ID만으로 갱신하면 마지막 요청의 소유자 정보와 두 건의 예약이 남을 수 있다. 이를 막기 위해 다음 조건을 적용했다.

- 같은 회차의 한 좌석에 유효한 예약을 중복으로 만들지 않는다.
- 요청한 회차에 속한 좌석만 공연 시작 전에 선점할 수 있다.
- 좌석 변경과 예약 저장을 한 트랜잭션으로 처리한다.

## 동시성 제어 방식 비교

| 방식 | 적용 범위와 판단 |
| --- | --- |
| JVM 내부 락 | 같은 JVM 내부에서만 요청을 조정할 수 있다. |
| DB 비관적 락 | `SELECT ... FOR UPDATE`로 좌석 행을 잠근다. 경쟁 요청은 DB 커넥션을 점유한 채 대기한다. |
| Redisson 분산락 | 여러 인스턴스가 같은 좌석 키를 사용한다. 예약 트랜잭션을 시작하기 전에 대기 시간을 제한할 수 있다. |
| DB 조건부 갱신 | 현재 좌석 상태와 회차, 공연 시각을 검사하고 갱신한 행 수로 선점 여부를 판단한다. |

Redisson을 선택한 이유는 경쟁 요청이 DB 커넥션을 점유하기 전에 대기를 제한하고, Watchdog에 락 만료 시간 갱신을 맡길 수 있기 때문이다. 최종 선점 여부는 DB가 결정한다.

## 좌석 선점 성공 흐름

입장 권한을 확인한 뒤 [DistributedLockReservationFacade](../../src/main/java/com/ticketing/application/reservation/facade/DistributedLockReservationFacade.java)에서 예약 불가 캐시를 조회한다. 캐시에 없는 좌석은 전역 좌석 ID로 만든 키(`seat:10` 등)로 락을 획득한다.

```mermaid
sequenceDiagram
    participant F as ReservationFacade
    participant R as Redis / Redisson
    participant S as DefaultReservationService 프록시
    participant D as MariaDB
    F->>R: 예약 불가 캐시 조회
    F->>R: seat:{seatId} 락 획득 시도
    R-->>F: 획득 성공
    F->>S: reserve 호출
    S->>D: 트랜잭션 시작 · 좌석과 회차 조회
    S->>D: 조건부 좌석 갱신 · 예약 저장
    S->>D: COMMIT
    S-->>F: 예약 결과 반환
    F->>R: 락 해제
    F->>R: 임시 선점 캐시 기록
```

## DB 조건부 갱신

[SeatMapper.xml](../../src/main/resources/mapper/seat/SeatMapper.xml)의 `reserveIfAvailable`은 다음 조건으로 좌석을 갱신한다.

```sql
UPDATE seats AS s
INNER JOIN concert_schedules AS cs ON cs.schedule_id = s.schedule_id
SET s.status = 'TEMPORARY',
    s.member_id = #{memberId},
    s.updated_at = NOW()
WHERE s.seat_id = #{seatId}
  AND s.schedule_id = #{scheduleId}
  AND s.status = 'AVAILABLE'
  AND cs.concert_date > NOW()
```

먼저 선점한 요청이 커밋하면 뒤따른 요청은 `AVAILABLE` 조건을 만족하지 못한다. 앞선 요청이 롤백하면 다음 요청이 선점할 수 있다.

[DefaultReservationService.reserve()](../../src/main/java/com/ticketing/application/reservation/service/DefaultReservationService.java)는 영향받은 행 수를 확인한다.

```java
int updatedRows = seatMapper.reserveIfAvailable(seatId, scheduleId, memberId);
if (updatedRows != 1) {
    throw new SeatAlreadyReservedException(ALREADY_RESERVED);
}
```

정확히 한 행을 갱신했을 때만 예약을 저장한다. 좌석이 이미 선점됐거나 검사 직후 공연이 시작되면 갱신 결과가 0건이므로 같은 예외로 처리한다.

## 커밋과 락 해제 순서

트랜잭션이 걸린 메서드 내부의 `finally`에서 락을 풀면 Spring 프록시가 커밋하기 전에 다음 요청이 들어올 수 있다. 락 관리와 트랜잭션 처리를 별도 Bean으로 분리해 순서를 고정했다.

1. Facade가 [RedissonLockExecutor](../../src/main/java/com/ticketing/infrastructure/lock/executor/RedissonLockExecutor.java)를 통해 좌석 락을 획득한다.
2. `DefaultReservationService.reserve()`의 `REQUIRES_NEW` 트랜잭션에서 좌석을 갱신하고 예약을 저장한다.
3. 서비스 프록시가 커밋 또는 롤백을 마친 뒤 Executor의 `finally`에서 락을 해제한다.
4. 예약에 성공하면 Facade가 Redis에 임시 선점 상태를 기록한다.

## 예약 불가 캐시와 락 대기 한도

[SeatUnavailableCacheRepository](../../src/main/java/com/ticketing/infrastructure/persistence/seat/SeatUnavailableCacheRepository.java)에 예약 불가로 표시된 좌석은 락을 얻기 전에 `400`으로 응답한다. 캐시가 없거나 조회에 실패하면 락과 DB 검사를 진행한다.

[좌석 경합 실험](../performance/reservation-fast-fail.md)을 바탕으로 락 대기 한도를 200ms로 설정했다. 시간 안에 락을 얻지 못하면 [ReservationExceptionHandler](../../src/main/java/com/ticketing/api/reservation/controller/ReservationExceptionHandler.java)가 `429`와 `Retry-After: 1`을 응답한다.

## 테스트 결과

| 테스트 | 확인한 내용 | 결과 |
| --- | --- | --- |
| [DefaultReservationServiceTest](../../src/test/java/com/ticketing/application/reservation/service/DefaultReservationServiceTest.java) | 만료 시각 계산, 조건부 갱신 0행이면 저장 중단, 회차 불일치, 공연 시작 이후 거부 | 4개 통과 |
| [DistributedLockReservationFacadeTest](../../src/test/java/com/ticketing/application/reservation/facade/DistributedLockReservationFacadeTest.java) | 좌석 기반 락 호출, 캐시 적중 시 빠른 실패, 락 획득 시간 초과 처리 | 3개 통과 |
| [RedissonLockExecutorTest](../../src/test/java/com/ticketing/infrastructure/lock/executor/RedissonLockExecutorTest.java) | 획득 성공 시 작업 실행 후 해제, 획득 실패 예외 | 2개 통과 |
| [DefaultReservationServiceConcurrencyIntegrationTest](../../src/test/java/com/ticketing/application/reservation/service/DefaultReservationServiceConcurrencyIntegrationTest.java) | 분산락 없는 20개 스레드 경합, 공연 시작 이후 DB 갱신 거부 | 2개 통과 |
| [ReservationConcurrencyTest](../../src/test/java/com/ticketing/application/reservation/facade/ReservationConcurrencyTest.java) | 기본 Facade에 100건 제출 후 단일 예약 확인 | 1개 통과 |
| [RedissonWatchdogIntegrationTest](../../src/test/java/com/ticketing/infrastructure/lock/executor/RedissonWatchdogIntegrationTest.java) | 작업 중 TTL 갱신, 명시적 leaseTime 이후 만료 | 별도 실행 2개 통과 |
