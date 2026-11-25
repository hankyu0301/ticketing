# GitHub Actions와 Nginx를 활용한 Blue/Green 배포와 롤백

GitHub Actions에서 테스트와 Docker 이미지 빌드를 실행하고, Nginx로 Blue/Green 트래픽을 전환한다.

## CI/CD 구성

```mermaid
flowchart TD
    A[main 대상 PR] --> B[스크립트 검사 · 테스트]
    C[main push] --> B
    B -->|push이고 ENABLE_CD=true| D[Docker 이미지 빌드 · GHCR 발행]
    D --> E["Self-hosted Runner"]
    E --> F[비활성 앱 기동 · 직접 헬스체크]
    F --> G[Nginx 전환 · 경유 헬스체크]
    G --> H[대기 후 재확인 · 이전 앱 종료]
```

[CI/CD workflow](../../.github/workflows/ci-cd.yml)는 `main` 대상 PR에서 스크립트 검사와 테스트를 실행한다. `main`에 푸시하고 `ENABLE_CD=true`일 때만 이미지를 GHCR에 발행하고 배포한다.

## 이미지 버전 관리

GHCR에 같은 이미지를 `main`과 전체 커밋 SHA로 태그해 발행한다. 배포와 롤백에는 `ghcr.io/<owner>/<repository>:<전체 커밋 SHA>`를 지정한다.

## 빌드 캐시 최적화

테스트에는 `setup-java`의 Gradle 캐시를, 이미지 빌드에는 BuildKit의 `type=gha` 캐시를 사용했다. [Dockerfile](../../Dockerfile)에서는 의존성을 준비한 뒤 소스를 복사해 코드가 바뀌어도 의존성 레이어를 재사용한다.

| 측정 대상 | 캐시 미사용 | 캐시 사용 | 단축률 |
| --- | ---: | ---: | ---: |
| Gradle 테스트 job | 170초 | 95초 | **44.1%** |
| Docker 이미지 빌드 job | 105초 | 23초 | **78.1%** |

[캐시 벤치마크 workflow](../../.github/workflows/cache-benchmark.yml)에서 동일 커밋(`c1615d3`)으로 캐시를 준비한 뒤 3회 측정한 작업 시간의 중앙값이다. 이미지 발행과 배포 시간은 제외했다. [GitHub Actions 실행 기록](https://github.com/hankyu0301/ticketing/actions/runs/39347332750)

## Blue/Green 배포

[Blue/Green Compose](../../docker-compose.bluegreen.yml)의 두 앱은 MariaDB·Redis·RabbitMQ를 공유한다. Blue가 요청을 처리하는 동안 Green에 새 이미지를 띄우고, 상태 확인이 끝나면 Nginx의 요청 대상을 바꾼다.

| 경로 | 기본 주소 | 역할 |
| --- | --- | --- |
| Nginx | `127.0.0.1:18000` | 서비스 요청 경로 |
| Blue | `127.0.0.1:18080` | Blue 앱 직접 확인 |
| Green | `127.0.0.1:18081` | Green 앱 직접 확인 |

전환 중에는 두 앱이 함께 실행될 수 있다. [배포 스크립트](../../infra/deploy/blue-green-deploy.sh)의 `active_color()`는 Nginx upstream 설정을 읽고, 해당 앱이 실행 중인지 확인해 현재 서비스 중인 앱을 판별한다.

## 헬스체크 및 트래픽 전환

1. 비활성 앱을 실행하고 해당 포트의 `/actuator/health`를 확인한다.
2. 기존 Nginx 설정을 백업한 뒤 upstream을 새 앱으로 바꾼다.
3. `nginx -t`로 설정을 검사하고 `nginx -s reload`로 반영한다.
4. Nginx를 경유하는 `http://127.0.0.1:18000/actuator/health`를 확인한다.
5. 기본 10초를 기다린 뒤 같은 경로를 다시 확인하고 이전 앱을 중지한다.

앱에 직접 요청해 기동 상태를 확인하고, Nginx를 거쳐 한 번 더 요청해 프록시 설정 오류를 찾는다. `check_url()`은 `curl --fail`로 최대 30회 확인한다. 이전 앱의 종료 대기 시간은 `DRAIN_SECONDS`로 조절한다.

## 배포 실패 복구와 롤백

| 실패 지점 | 스크립트의 처리 |
| --- | --- |
| 새 앱 기동·직접 헬스체크 | 새 앱을 중지하고 기존 앱과 요청 경로 유지 |
| Nginx 설정 검사·reload·전환 후 검사 | 백업 설정 복원 → reload → 기존 경로 응답 확인 → 새 앱 중지 |
| 기존 경로 복구 확인도 실패 | 앱과 백업을 보존하고 오류로 종료 |

복구에 실패해 Nginx 설정 백업(`.bak`)이 남아 있으면 다음 배포를 중단해 복구 자료를 보존한다.

배포 후 롤백하려면 [Rollback workflow](../../.github/workflows/rollback.yml)에서 `main`을 선택하고 이전 이미지의 소문자 40자리 커밋 SHA를 입력한다. 현재 `main`의 스크립트로 해당 이미지를 기동하고 같은 절차로 트래픽을 전환한다.

## 배포 상태 관리

- **배포 경로** — 체크아웃 과정에서 Nginx 설정이 사라지지 않도록 Compose 파일, 스키마, Nginx 설정을 `$HOME/ticketing-deploy`에 보관한다.
- **데이터** — `ticketing-local` 프로젝트의 MariaDB와 RabbitMQ 볼륨은 앱 교체 시 유지한다.
- **동시 실행 방지** — 배포와 롤백은 `cd-local` 그룹을 공유한다. 스크립트를 직접 실행할 때도 `flock -n`으로 `.deploy.lock`을 획득해야 한다.

## 배포 환경 설정

배포 호스트에 Docker, Docker Compose, Bash, `curl`, `flock`을 설치한다. 저장소의 **Settings → Actions → Runners**에서 배포용 러너를 등록하고 다음 라벨을 확인한다.

```yaml
runs-on: [self-hosted, linux, x64, ticketing-deploy]
```

러너 디렉터리에서 `./run.sh`를 실행하고 저장소의 Actions 변수에 `ENABLE_CD=true`를 설정한다.

| 저장소 변수 | 기본값 | 용도 |
| --- | --- | --- |
| `LOCAL_DEPLOY_DIR` | `$HOME/ticketing-deploy` | 배포 파일·Nginx 상태 보관 |
| `LOCAL_DEPLOY_PORT` | `18000` | Nginx 접속 포트 |
| `BLUE_PORT` · `GREEN_PORT` | `18080` · `18081` | 앱 직접 확인 포트 |
| `APP_HEALTH_PATH` | `/actuator/health` | 배포 확인 경로 |
| `ACTIVE_APP_DRAIN_SECONDS` | `10` | 전환 후 이전 앱 종료 전 대기 |

GHCR 로그인에는 `GITHUB_TOKEN`을 사용한다. 이미지 발행에는 `packages: write`, 배포 및 롤백에는 `packages: read` 권한을 부여한다.

기본 설정에서 상태와 로그를 확인하는 명령은 다음과 같다.

```bash
cd "$HOME/ticketing-deploy"

APP_DIR="$PWD" docker compose --project-name ticketing-local \
  -f docker-compose.bluegreen.yml ps -a

APP_DIR="$PWD" docker compose --project-name ticketing-local \
  -f docker-compose.bluegreen.yml logs --tail=100 nginx app-blue app-green

curl --fail http://127.0.0.1:18000/actuator/health
```
