# 예약 부하 테스트로 Tomcat·HikariCP 병목 분석하기

좌석 경합을 제외하고 예약 API의 처리량을 확인하기 위해 요청마다 다른 좌석을 선택했다. 초당 500회씩 60초 동안 부하를 주자 HTTP 실패율은 0%였지만, 예정된 반복 중 4,438회는 시작하지 못했다.

## 실험 조건

| 항목 | 실험 조건 |
| --- | --- |
| 실행 환경 | Docker Compose, `loadtest` 프로필, MariaDB 10.6·Redis 7 |
| 요청 목표 | 60초 동안 30,000회, 초당 500회 |
| 사용자 세션 | 최대 1,000개 |
| 좌석 | 같은 회차의 서로 다른 좌석 50,000석 |
| 기존 데이터 | 회원 10만 명, 예약 이력 30만 건, 결제 이력 24만 건 |
| 포함한 처리 | 세션·CSRF, active 검증, Redisson 락, 좌석 변경, 예약 저장 |
| 제외한 처리 | 대기열 진입·순번 대기, BCrypt 로그인, 결제·RabbitMQ 처리량 |

전용 세션 API로 인증을 준비하고 사용자를 Redis active set에 미리 등록했다. 예약 시 입장 권한 확인과 만료 시각 연장은 유지했다. 매번 기준 DB 볼륨을 복사해 좌석 상태를 맞췄다.

## 병목 관측

k6의 `constant-arrival-rate` 실행에서 25,563회를 완료했다. 시작 시점에 가상 사용자를 확보하지 못한 반복은 `dropped_iterations`에 기록되므로 HTTP 실패율만으로는 목표 부하 달성 여부를 알 수 없다.

| 지표 | 초기 관측 | 의미 |
| --- | ---: | --- |
| Tomcat busy threads | 200 / 200 | 요청 처리 스레드가 상한까지 사용됨 |
| Hikari pending | 최대 50 | DB 커넥션을 기다리는 작업 발생 |
| Hikari idle | 0 | 즉시 빌릴 수 있는 커넥션이 없음 |
| DB row lock wait | 0 | 관측 구간에서 행 락 대기가 나타나지 않음 |

## 대안 비교

| 접근 | 기대하는 효과 | 선택할 때 확인할 점 |
| --- | --- | --- |
| SQL·인덱스부터 튜닝 | DB 실행 시간이 길 때 쿼리 비용 감소 | 느린 SQL과 실행계획이 원인이라는 근거가 필요하다. |
| Tomcat 스레드만 확대 | 더 많은 요청을 동시에 처리 | DB 커넥션 대기가 그대로면 대기하는 스레드만 늘 수 있다. |
| Tomcat·Hikari를 함께 조정 | 관측된 스레드 포화와 커넥션 대기를 완화 | DB의 연결 여력과 변경 후 지연을 함께 확인해야 한다. |

Tomcat 스레드가 모두 사용 중이었고 HikariCP 커넥션을 기다리는 작업도 최대 50개였다. 스레드만 늘리면 커넥션 대기가 길어질 수 있어 두 설정을 함께 조정했다.

## 설정 변경과 결과

[application-loadtest.yml](../../src/main/resources/application-loadtest.yml)에 반영된 주요 설정은 다음과 같다.

```yaml
server:
  tomcat:
    threads:
      max: 400
      min-spare: 50
    accept-count: 200

spring:
  datasource:
    hikari:
      maximum-pool-size: 60
      minimum-idle: 20
```

설정 참고 자료 · [HikariCP 공식 문서](https://github.com/brettwooldridge/HikariCP#configuration-knobs-baby) · [Tomcat 공식 문서](https://tomcat.apache.org/tomcat-10.1-doc/config/http.html)

| 지표 | 조정 전 | 조정 후 |
| --- | ---: | ---: |
| 완료 iterations | 25,563 | 29,439 |
| dropped iterations | 4,438 | 561 |
| 예약 API 평균 | 861.22ms | 189.98ms |
| 예약 API p95 | 3,907.23ms | 1,271.36ms |
| Hikari pending 최대 | 50 | 0 |
| Tomcat busy 최대 | 200 / 200 | 314 / 400 |
| HTTP 실패율 | 0 | 0 |

**예약 API p95가 67.5% 감소했고 커넥션 대기도 관측되지 않았다.** 다만 561회는 여전히 시작하지 못해 이 실행에서 목표 요청량을 모두 처리하지는 못했다.

## 별도 계측 실행

내부 Timer를 추가하고 데이터를 초기화한 뒤 다시 측정했다. 30,000건이 모두 성공했고 DB의 예약 건수와 좌석 상태도 일치했다.

| 지표 | 별도 계측 실행 |
| --- | ---: |
| 예약 요청 수 | 30,000 |
| dropped iterations | 0 |
| HTTP 실패율 / 예약 성공률 | 0% / 100% |
| 예약 API p95 | 86.05ms |
| DB에 반영된 예약 | 30,000건 |
| `TEMPORARY` / `AVAILABLE` 좌석 | 30,000석 / 20,000석 |
| Hikari active 최대 | 38 / 60 |
| Hikari pending 최대 | 3 |
| Tomcat busy 최대 | 177 / 400 |

계측 조건이 달라진 이번 실행의 86.05ms는 설정 변경 효과 계산에서 제외했다. 응답 시간은 k6의 요청 전송·대기·수신 시간을 합산한 값이다. [k6 지표 정의](https://grafana.com/docs/k6/latest/using-k6/metrics/reference/)

후속 실험 · [같은 좌석에 요청이 몰릴 때의 락 경합과 빠른 실패 효과](./reservation-fast-fail.md)
