# 결제 Outbox 선점 UPDATE의 데드락

여러 발행 워커가 같은 결제 이벤트를 읽더라도 한 워커만 상태를 `READY`에서 `PROCESSING`으로 변경해야 한다. 다른 워커는 갱신한 행이 0개라는 결과를 받고 다음 후보로 넘어가야 한다. 일부 실행에서 이 경로가 MariaDB 오류 1213으로 끝났다.

## 원인 추적

[후보 조회와 선점 SQL](../../src/main/resources/mapper/payment/PaymentOutboxMapper.xml)은 목적이 다르다.

- `findReadyCandidates`는 실행 가능한 이벤트를 발행 가능 시각 순으로 탐색한다. 이때 `(status, available_at, id)` 보조 인덱스가 유용하다.
- `tryClaim`은 이미 ID를 알고 있는 한 건을 갱신한다. 그런데 ID 조건이 있어도 옵티마이저가 같은 보조 인덱스를 선택하는 경우가 있었다.

일반 반복 시험에서는 서버의 데드락 카운터, 예외 코드, `SHOW ENGINE INNODB STATUS`를 기록했다. 별도 관측 시험에서는 기본 키 레코드를 잠시 잠가 두 워커의 대기를 관찰했다. `SHOW EXPLAIN FOR`로 실행 중인 UPDATE의 검색 경로를 확인하고, 연결 ID와 트랜잭션 ID로 잠금 대기 정보와 교착 보고서를 대조했다.

1. 첫 워커는 READY 인덱스 항목을 잠갔다. 두 번째 워커는 같은 인덱스를 검색하다가 잠금을 기다렸다.
2. 첫 워커가 상태를 바꾸면 인덱스에 `PROCESSING` 항목을 넣어야 한다. 이 삽입 의도 잠금 요청도 대기하게 됐다.
3. 두 워커의 검색과 삽입 대기가 맞물렸다. 관측을 위해 건 기본 키 잠금을 해제한 뒤에도 두 워커 사이에 순환 대기가 발생했다.

## 변경 범위와 선택 이유

선점 UPDATE에만 아래 힌트를 적용했다. 상태·실행 시각·시도 횟수 조건, 토큰 발급, 격리 수준은 유지했다.

```diff
-UPDATE payment_outbox
+UPDATE payment_outbox FORCE INDEX (PRIMARY)
```

같은 ID의 워커들이 먼저 기본 키 레코드에서 차례를 기다린다. 앞선 워커가 커밋하면 나머지는 READY 조건을 만족하지 않아 선점에 실패한다. 상태 변경에 따른 보조 인덱스 갱신은 여전히 발생한다.

- 별도 `SELECT … FOR UPDATE`로 먼저 잠그면 DB 왕복이 한 번 늘어난다.
- `READ COMMITTED`로 변경하면 다른 읽기 연산의 동작도 달라진다.
- 데드락 재시도만 적용하면 잠금 순환의 원인이 남는다.

실험에서는 선점 UPDATE의 인덱스 힌트만 변경했다.

## 원본 실험 결과

아래 수치는 2026년 11월 11일 `ticketing-lab`에서 같은 선점 SQL과 테스트로 수행한 전후 비교 기록이다. MariaDB 10.6.24, REPEATABLE READ, HikariCP 최대 연결 5개, 워커 8개를 사용했다. 초기 조사와 관측용 잠금을 추가한 실행은 반복 시험 집계에서 제외했다.

| 조건 | 변경 전 | 변경 후 |
| --- | ---: | ---: |
| READY 1건에 동시 선점, 10회 중 통과 | 1회 | 10회 |
| 위 시험의 DB 데드락 누적 건수 | 25건 | 0건 |
| 회차별 최종 선점 성공 | 1건 | 1건 |
| READY 1,000건에서 같은 ID 경합 | 10회 통과 | 10회 통과 |
| READY 1,000건에서 서로 다른 ID 선점 | 10회 통과 | 10회 통과 |
| 별도 관측 시험의 실제 검색 인덱스 | idx_payment_outbox_ready | PRIMARY |

같은 이벤트에 대한 선점은 변경 전후 모두 한 워커만 성공했다. 변경 후에는 나머지 워커도 데드락 예외 없이 종료했다. 검증 범위는 표에 기재한 선점 경합 조건으로 한정한다.

## 재현

Java 17과 Docker가 필요하다. [통합 테스트](../../src/test/java/com/ticketing/application/payment/outbox/PaymentOutboxIntegrationTest.java)는 애플리케이션의 Mapper로 MariaDB에서 선점 경합을 재현한다. 진단 테스트는 아래 명령으로 활성화한다.

```bash
OUTBOX_CLAIM_DIAGNOSTICS=true bash ./gradlew test --rerun-tasks --tests '*PaymentOutboxIntegrationTest'
```

테스트 결과는 `build/reports/tests/test/index.html`, 잠금과 실행 계획 기록은 `build/outbox-claim-review/`에서 확인한다. 변경 전과 비교할 때는 별도 복사본에서 힌트만 제거해 반복 시험을 실행한다. 관측 시험은 수정 후 실행 계획인 `PRIMARY`를 검사한다.
