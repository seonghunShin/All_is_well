# All is well 예약 백엔드

Java 17과 Spring Boot 3.5로 구현한 캡스톤 프로젝트의 로컬 백엔드입니다. 바로 옆 `all-is-well-frontend`는 팀원 React 화면을 바탕으로 계정, 대기열, 가상 좌석 선점, KG이니시스 카드 테스트 결제 및 예약 조회·취소를 연결한 버전입니다.

## 팀원 React와 실행

백엔드 폴더의 PowerShell에서 다음 명령을 실행합니다. 항공편 검색에 사용할 Ignav 키를 첫 두 줄로 설정합니다. 백엔드의 로컬 `.env`에 키를 이미 넣었다면 실행 명령만 사용합니다. 항공편을 선택해 예약을 확정하려면 [PortOne KG이니시스 카드 테스트 결제 설정](#portone-kg이니시스-카드-테스트-결제)을 완료합니다.

```powershell
$key = Read-Host 'Ignav API 키' -AsSecureString
$env:IGNAV_API_KEY = [System.Net.NetworkCredential]::new('', $key).Password
.\mvnw.cmd spring-boot:run
```

옆의 `all-is-well-frontend` 폴더에서 별도 터미널을 열어 아래 명령을 실행합니다. `npm.cmd ci`는 처음 한 번 실행합니다.

```powershell
npm.cmd ci
npm.cmd run dev
```

Vite가 표시한 주소를 브라우저에서 엽니다. 로그인 세션 쿠키를 계속 사용하려면 같은 주소로 접속합니다. `GET http://127.0.0.1:4000/api/health`로 Spring Boot의 응답을 확인할 수 있습니다. 연동판에는 12월 1일 공유된 팀원 React의 여행지 추천 및 회원 관리 화면이 반영되어 있습니다.

## 팀원 SQLite 사용

Spring Boot는 기본적으로 `data/teammate.db`의 `users` 테이블을 사용합니다. 팀원에게 받은 폴더를 처음 연결할 때는 해당 폴더의 `server/data/app.db`를 아래 스크립트로 가져옵니다. 받은 위치가 다르면 명령의 경로를 바꿉니다. 같은 폴더에 있는 WAL 파일의 변경 사항도 복사본에 반영됩니다. 스크립트는 기존 대상 파일이 있으면 종료합니다.

```powershell
python scripts/import-teammate-db.py "C:/Users/USER/Downloads/1201/all-is-well-test--main/server/data/app.db"
```

기존 Spring H2 파일 `data/all-is-well.mv.db`가 있으면 첫 실행 때 회원과 예약 상태를 SQLite로 옮깁니다. 같은 이메일의 회원은 팀원 DB의 로그인 정보를 사용하고 기존 예약을 이어서 볼 수 있습니다. 기존 로그인 세션은 새로 로그인하면 다시 생성됩니다. SQLite 복사본과 H2 원본은 모두 Git에서 제외됩니다.

| 화면 또는 실습 | 처리 방식 |
|---|---|
| 항공편 검색 | `POST /api/flights/search`로 Ignav 편도 운임을 조회합니다. 왕복은 가는 편을 선택한 뒤 반대 방향을 오는 날로 조회합니다. 같은 검색 조건의 결과를 캐시합니다. |
| 판매처 링크 조회 | React → `POST /api/flights/booking-links` → Ignav 링크 조회. |
| 회원가입·로그인 | `/api/auth/signup`, `/api/auth/login`, `/api/auth/me`, `/api/auth/logout`과 서버 세션 사용. |
| 좌석 선택·예약 | 입장 순번과 좌석 선점 상태를 표시합니다. 카드 테스트 결제 승인 뒤 서버가 예약을 확정합니다. |
| 내 예약과 취소 | 로그인 계정의 예약을 조회합니다. 출발 전 취소 시 서버에서 좌석을 해제합니다. |

## 관리자 계정

백엔드 폴더의 로컬 `.env` 또는 서버 환경변수에 `ADMIN_ID`와 `ADMIN_PASSWORD`를 설정하고 서버를 실행합니다. 기존 회원 이메일과 겹치지 않는 관리자 ID를 지정하세요. 로그인 화면에서 관리자 ID와 비밀번호를 입력하면 헤더에서 **관리자** 메뉴를 열 수 있습니다. 설정 파일은 Git에서 제외됩니다.

관리자는 회원 통계와 목록을 조회하고 권한·이용 상태를 변경할 수 있습니다. 목록에서 회원을 삭제하면 로그인과 기존 세션이 차단되며 예약 기록은 보존됩니다. 서버 설정으로 등록한 관리자 계정은 설정에서 관리합니다.

## 계정 기반 예약

화면에서 회원가입 → Ignav 항공편 검색 → 대기열 입장 → 좌석 선점 → PortOne의 KG이니시스 카드 테스트 결제 → 내 예약 또는 취소로 진행합니다. 왕복을 선택하면 서버는 두 구간을 함께 선점하고, 한 번의 결제 승인으로 확정합니다. 검색 운임은 여정에 표시하며 카드 테스트 금액은 편도와 왕복 모두 1,000원입니다. 좌석과 예약 내역은 프로젝트의 실습 데이터입니다.

| 요청 | 동작 |
|---|---|
| `POST /api/bookings/queue` | 로그인 계정의 입장을 요청하고 `token`과 대기 상태를 반환합니다. |
| `GET /api/bookings/queue` | 대기 순번이나 입장 여부를 조회합니다. |
| `DELETE /api/bookings/queue` | 해당 계정의 대기·입장을 종료하고 선점 중인 좌석을 돌려놓습니다. |
| `GET /api/bookings/availability?offerId=…` | 선택 불가 좌석과 좌석별 추가 금액을 조회합니다. |
| `POST /api/bookings/holds` | 편도는 `{offerId,seats}`, 왕복은 `{legs:[{offerId,seats},{offerId,seats}]}`로 요청합니다. 서버는 구간별 유효성을 확인하고 최종 금액을 계산합니다. |
| `DELETE /api/bookings/holds/{holdId}` | 해당 계정의 좌석 선점을 해제합니다. |
| `POST /api/bookings/holds/{holdId}/portone` | 선점한 좌석의 테스트 주문 번호와 PortOne 결제창에 필요한 값을 준비합니다. |
| `POST /api/bookings/payments/{orderId}/portone/verify` | 로그인한 이용자의 주문을 PortOne에서 조회하고 승인 정보를 검증해 예약을 확정합니다. |
| `POST /api/payments/portone/webhook` | 설정된 경우 서명된 PortOne 결제 완료 알림을 받고 같은 서버 검증을 실행합니다. |
| `GET /api/bookings/payments/{orderId}` | 로그인한 계정의 승인 상태와 확정된 예약을 조회합니다. |
| `GET /api/bookings` | 로그인 계정의 예약 내역을 조회합니다. |
| `POST /api/bookings/{code}/cancel` | 로그인 계정의 예약을 취소합니다. |

대기열 조회, 좌석 선점 및 결제 준비 요청에는 `X-Queue-Token`도 함께 보냅니다. 로그인 계정과 예약 내역은 기본 로컬 SQLite 파일 `data/teammate.db`에 저장되므로 서버를 다시 실행한 뒤에도 로그인하면 조회할 수 있습니다.

## PortOne KG이니시스 카드 테스트 결제

[포트원 콘솔](https://admin.portone.io/)의 **결제 연동 → 연동 정보 → 채널 관리**에서 **테스트 연동 → KG이니시스 → V2 결제창 일반/정기결제 및 API 수기/정기결제**를 선택합니다. 일반결제 테스트 상점 ID로 `INIpayTest`를 선택합니다. 테스트 채널의 채널 키, 해당 상점의 상점 ID와 V2 API Secret을 백엔드 폴더의 로컬 `.env`에 설정한 뒤 Spring Boot를 다시 실행합니다. API Secret은 백엔드에서만 읽습니다.

```dotenv
PORTONE_STORE_ID=
PORTONE_TEST_CHANNEL_KEY=
PORTONE_API_SECRET=
PORTONE_ORIGIN=http://localhost:5173
```

React는 설정한 주소에서 엽니다. 이메일 주소가 있는 계정으로 로그인하고 좌석을 선점한 뒤 휴대전화 번호를 입력해 **KG이니시스 테스트 결제창**을 엽니다. 결제 결과가 돌아오면 Spring Boot가 PortOne에 결제 ID를 조회합니다. 주문·상점·채널, KG이니시스 V2 테스트 카드 승인, 결제 금액 1,000원과 미취소 상태가 모두 일치할 때 예약을 한 건만 확정합니다. 결과가 대기 중이면 화면에서 상태를 다시 확인할 수 있습니다.

입장 후 첫 결제를 시작하면 카드 인증을 위해 최대 3분을 확보합니다. 같은 입장에서 재시도할 때는 남은 시간으로 진행합니다. 선점 만료 뒤에 승인된 테스트 거래가 조회되면 화면에 거래 확인 상태가 표시됩니다.

강의처럼 웹훅을 사용할 때는 포트원 콘솔에 공개 HTTPS의 `/api/payments/portone/webhook` 주소를 등록하고, 테스트 웹훅 버전을 `2024-04-25`로 지정합니다. 콘솔에서 발급한 서명 시크릿은 백엔드의 `PORTONE_WEBHOOK_SECRET`으로 설정합니다. 로컬 실행은 결제창 복귀 후 서버 조회로도 예약을 확정할 수 있습니다.

PortOne은 KG이니시스 테스트 카드가 실제 승인되며 당일 자정 전에 자동 취소된다고 안내합니다. 예매 화면의 **예약 취소**는 실습 예약과 좌석을 처리합니다. 카드 승인·취소 내역은 카드사에서 확인합니다.

[PortOne KG이니시스 V2 연동](https://developers.portone.io/opi/ko/integration/pg/v2/inicis-v2) · [채널 설정 및 테스트 승인 취소 안내](https://help.portone.io/content/inicis) · [웹훅 연동](https://developers.portone.io/opi/ko/integration/webhook/readme-v2)

## 서버 예약 API 실습

백엔드가 실행 중일 때 백엔드 폴더의 다른 PowerShell에서 `./scripts/demo-reservation.ps1`을 실행하면 실습 대기열에서 가상 좌석 `13A`을 선점하고 결제 없는 예약 확정 요청이 차단되는지 확인할 수 있습니다.

대기열 입장 요청으로 받은 토큰을 다음 요청의 `X-Queue-Token` 헤더에 넣습니다. `flightKey`는 실습용 항공편 식별자입니다.

| 요청 | 동작 |
|---|---|
| `POST /api/reservations/queue` | 세션을 등록하고 입장 상태나 대기 순번을 반환합니다. |
| `GET /api/reservations/queue` | 입장 상태, 대기 순번 및 유효시간을 조회합니다. |
| `DELETE /api/reservations/queue` | 실습 세션이 대기열에서 나갑니다. 진행 중인 좌석 선점도 해제합니다. |
| `POST /api/reservations/holds` | `{"flightKey":"GMP-CJU-DEMO","seats":["13A"]}`로 가상 좌석을 선점합니다. |
| `DELETE /api/reservations/holds/{holdId}` | 해당 세션의 가상 좌석 선점을 해제합니다. |
| `POST /api/reservations/holds/{holdId}/confirm` | 결제 없는 확정 요청에는 `403 PAYMENT_REQUIRED`을 반환합니다. |

기본 설정은 동시 입장 3명, 선점 2분, 세션당 분당 요청 60회입니다. 로컬 Redis가 실행 중이면 아래 설정으로 대기열·좌석·예약 상태를 Redis에서 원자적으로 갱신합니다. 회원 계정은 SQLite를 사용합니다. 실습용 메모리 저장소는 `BOOKING_STORE=memory`로 선택합니다.

```powershell
$env:BOOKING_STORE = 'redis'
$env:REDIS_HOST = '127.0.0.1'
$env:REDIS_PORT = '6379'
.\mvnw.cmd spring-boot:run
```

같은 Redis를 공유하는 여러 실습 환경에는 서로 다른 `BOOKING_REDIS_KEY`를 지정합니다. Redis를 켜고 아래 명령을 실행하면 두 서버의 상태 공유, 같은 좌석의 동시 선점, 선점 만료 후 재선점, 결제 재시도를 검사합니다. 테스트마다 별도 키를 사용하고 그 키를 정리합니다.

```powershell
$env:REDIS_TEST_ENABLED = 'true'
.\mvnw.cmd test '-Dtest=RedisBookingStorageTest'
Remove-Item Env:REDIS_TEST_ENABLED
```

서버 로그는 기본값 `logs/reservation-events.jsonl`에 저장되며 `BOOKING_LOG_FILE`로 위치를 지정할 수 있습니다. 대기 등록 시각, 실제 입장 전환 시각, 요청 제한, 예약 확정을 가명 세션 ID로 연결합니다.

## Isolation Forest 실험

Python 3.11 이상에서 아래 명령을 실행합니다.

```powershell
python -m pip install -r experiment/requirements.txt
python experiment/isolation_forest.py --demo
```

실제 실습 로그로 분석할 때는 정상 학습, 정상 기준 조정, 평가를 별도 세션으로 수집합니다. 라벨 CSV의 열은 `sessionId,label`이고 값은 `normal` 또는 `abuse`입니다.

```powershell
python experiment/isolation_forest.py --train logs/train.jsonl --calibrate logs/calibration.jsonl --evaluate logs/evaluation.jsonl --labels logs/labels.csv --scores logs/scores.jsonl
```

분석 스크립트는 로그를 입력받아 이상 점수를 기록하고, 평가 라벨에 대해 기본 규칙과 AI 판정의 탐지율·오탐률을 비교합니다. `--demo`는 합성 데이터 예시입니다. `experiment/prepare_dataset.py`에 `--events`, `--manifest`, `--output-dir`를 지정하면 학습·기준 조정·평가 데이터를 분리할 수 있습니다. `--events`와 `--manifest`는 여러 번 지정할 수 있고, CSV의 `runId`를 쓰면 같은 시험의 세션을 한 분할에 유지합니다.

서버 단독 실행의 기본값은 `TRAFFIC_MODE=off`입니다. 실제 예약 로그에서 학습·기준 조정용 파일을 준비한 뒤, 서버를 실행할 터미널에서 `$env:TRAFFIC_MODE = 'observe'`를 설정하고 Python 워커를 별도 터미널에서 실행하세요.

```powershell
python experiment/traffic_worker.py --train logs/dataset/train.jsonl --calibrate logs/dataset/calibration.jsonl --events logs/reservation-events.jsonl --scores logs/traffic-scores.json
```

`observe`에서는 점수와 서버 판단만 기록합니다. 검토 후 `enforce`로 시작하면 높은 이상 점수와 같은 대기 세션에서 최근 30초 안에 실제 좌석 선점을 두 번 이상 해제한 기록이 함께 있을 때 새 선점 요청을 일시적으로 제한합니다. 이미 확보한 좌석의 확정·해제, 예약 취소는 기존 규칙으로 처리합니다. 점수 파일이 없거나 오래되면 기존 규칙으로 처리합니다. `TRAFFIC_SCORES_FILE`과 워커의 `--scores`는 같은 파일을 가리켜야 합니다.

## 로컬 비교 시험

아래 실험은 테스트 클래스를 사용해 루프백 주소에 별도의 Spring Boot 서버를 시작합니다. 격리된 SQLite와 가상 좌석으로 기본 규칙과 AI 병행 방식에 같은 시나리오를 적용하며 실험 전용 예약 확정으로 카드 승인 없이 완료 지표를 측정합니다. 학습과 기준 조정에 쓰는 세션은 비교 시험에 사용하지 않습니다.

| 시나리오 | 확인하는 내용 |
|---|---|
| 일반 예약 | 가족 3인이 좌석을 한 번 바꾸고 세 좌석으로 예약을 마칩니다. |
| 정상 이용 급증 | 정상 세션 6개가 동시 입장 정원 3명인 대기열에 연달아 진입합니다. 입장 순서와 정상 예약 성공률을 비교합니다. |
| 반복 선점 혼합 | 정상 세션 4개와 반복 선점·해제 세션 2개가 함께 예약합니다. 일부 정상 이용자는 같은 좌석이 이미 잡혀 있으면 대체 좌석을 선택합니다. |
| 왕복 복편 충돌 | 서로 다른 가는 편과 같은 오는 편 좌석을 고른 두 세션이 경합합니다. Java 테스트에서 한 예약만 선점되고 다른 가는 편 좌석을 즉시 선점할 수 있는지 검사합니다. |

```powershell
python -m pip install -r experiment/requirements.txt
.\mvnw.cmd package
python experiment/run_local_trial.py --jar target/all-is-well-backend-0.1.0-SNAPSHOT.jar --repetitions 3
```

출력 경로의 `comparison.csv`와 `comparison.json`에서 입장 순서, 정상 이용자 예약 성공률·대기시간·오탐 제한율, 좌석 경합 건수를 확인합니다. AI가 의심으로 분류한 세션과 서버가 실제 제한한 세션은 구분해 집계합니다. `sessions.csv`로 회차별 결과를 확인할 수 있습니다. 실험 중 측정한 수치는 해당 로컬 시나리오의 결과입니다.

### 좌석 재선점 정책 비교

합성 예약 로그만 사용하는 오프라인 시험입니다. Spring Boot, Redis, Ignav 키 없이 실행합니다.

```powershell
python experiment/compare_isolation_forest.py
python -m unittest discover -s experiment -p "test_isolation_forest_comparison.py" -v
```

해제 횟수가 같은 정상·남용 세션, 특가 시작 시 정상 세션 급증, 학습과 기준 설정에 없던 남용 패턴을 재현합니다. 동일한 로그에 해제 횟수 규칙, 해제 횟수와 요청 간격 규칙, 해제 횟수와 Isolation Forest를 적용합니다. 기본 실행은 그룹당 40세션이며, `--sessions-per-group`과 `--seed`로 재현 조건을 지정할 수 있습니다.

`logs/isolation-forest-comparison-*` 아래 `comparison.csv`에서 남용 제한율, 정상 오제한율과 AI 점수 확보율을 확인합니다. `sessions.csv`에는 판단 시점과 세션별 결과가, `comparison.json`에는 판정 기준과 요약이 있습니다. 모의 예약률은 정상 이용자의 마지막 좌석 선점이 허용된 비율입니다. 대기열 처리량과 실제 예약 완료 여부는 위의 Spring Boot 로컬 비교 시험에서 확인합니다.

## 검증 및 참고

`./mvnw.cmd test`로 서버 테스트를 실행합니다. Java와 Maven 구성은 수업 코드의 구성을 따랐고, 대기열과 좌석 선점의 원자적 상태 처리는 flash-sale의 Redis 구현을 참고했습니다.

- [Spring Boot 수업 코드](https://github.com/seonghunShin/web2_koreait_springboot)
- [Spring Boot 심화 수업 코드](https://github.com/seonghunShin/web2_koreait_springboot_adv)
- [flash-sale 대기열·선점 예제](https://github.com/seonghunShin/flash-sale/tree/85d5c99/flashsale)
