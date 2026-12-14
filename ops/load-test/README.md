# 로컬 정상 서명 결제 재현

Docker Compose와 Java 21을 준비한다. 저장소 루트에서 아래 명령을 실행한다. DB는 루프백의 `13307`, 백엔드는 루프백의 `18081`을 사용한다. Compose 프로젝트와 볼륨은 `donworry-load-test`에 속한다.

HTTP 응답 시간과 자동 매입 완료 시간을 함께 확인하려면 [로컬 결제 모니터링](#로컬-결제-모니터링)을 사용한다.

## 전용 DB와 테스트 키 준비

```bash
export DONWORRY_LOAD_TEST_DB_PASSWORD="$(openssl rand -hex 24)"
export DONWORRY_HMAC_MASTER_KEY_V1="$(openssl rand -base64 32)"
export DONWORRY_MERCHANT_HMAC_CAKESHOP="$(openssl rand -base64 32)"

docker compose -f ops/load-test/compose.yml up -d --wait
```

새 볼륨을 만들 때마다 테스트 키와 DB 비밀번호를 생성한다. 동일 볼륨으로 재기동할 때는 처음 준비한 값을 사용한다. 결제를 재현할 셸에서도 같은 테스트 가맹점 키를 사용한다.

## 백엔드 기동

```bash
(
  cd backend
  DONWORRY_DB_HOST=127.0.0.1 \
  DONWORRY_DB_PORT=13307 \
  DONWORRY_DB_NAME=donworry_load_test \
  DONWORRY_DB_USER=donworry_load_test \
  DONWORRY_DB_PASSWORD="$DONWORRY_LOAD_TEST_DB_PASSWORD" \
  ./gradlew --no-daemon bootRun --args='--server.address=127.0.0.1 --server.port=18081 --payment.http.enabled=true --donworry.integration.legacy-import-enabled=true --donworry.scheduling.enabled=false --settlement.completion.enabled=false'
)
```

Flyway가 전용 DB에 마이그레이션을 적용하면 시드 가맹점 `CAKESHOP`이 생성된다. 첫 기동에서 [기존 키 이전 절차](../../docs/decisions/0052-merchant-key-management.md)에 따라 이 시험용 키를 해당 가맹점에 암호화해 저장한다.

## 정상 결제 한 건 실행

백엔드 기동이 끝나면 저장소 루트에서 실행한다. 첫 결제는 새 볼륨의 기본 FDS 규칙과 고객 이력으로 실행한다. 가맹점 연동 도구는 고객 참조 `354001`로 1,000원 결제를 보낸다.

```bash
printf '%s\n' "$DONWORRY_MERCHANT_HMAC_CAKESHOP" |
  python3 scripts/demo/merchant/merchant_connect.py \
    --base-url http://127.0.0.1:18081 --merchant-code CAKESHOP --payment --wait-captured
```

연결 확인은 HTTP `204`를 반환한다. 결제 접수 응답에서 HTTP 코드와 `paymentId`를 기록한다. 도구는 같은 ID의 가맹점 서명 조회로 최종 `CAPTURED`를 확인한다. 조회 응답의 본문이 `PENDING`이면 최대 30초 동안 재조회하고, 다른 결과나 시간이 초과되면 실패로 종료한다.

## 같은 결제의 매입과 정산 예정금 대조

`SET`의 숫자를 위에서 기록한 `paymentId`로 바꾸고 저장소 루트에서 실행한다.

```bash
docker compose -f ops/load-test/compose.yml exec -T mariadb sh -c \
  'MYSQL_PWD="$MARIADB_PASSWORD" exec mariadb -u "$MARIADB_USER" "$MARIADB_DATABASE"' <<'SQL'
SET @payment_id = 1;
SELECT p.payment_id, p.status AS payment_status, f.result AS fds_result,
       p.amount AS payment_amount, c.status AS capture_status, c.capture_amount,
       s.status AS settlement_status, s.card_fee_amount, s.pg_fee_amount, s.settlement_amount
FROM payments p
LEFT JOIN fds_evaluations f ON f.payment_id = p.payment_id
LEFT JOIN captures c ON c.payment_id = p.payment_id
LEFT JOIN settlements s ON s.payment_id = p.payment_id AND s.capture_id = c.capture_id
WHERE p.payment_id = @payment_id;
SQL
```

결과 한 행에서 `CAPTURED`, `ALLOW`, `COMPLETED`, `SCHEDULED`를 확인한다. 기본 시드의 카드 수수료율과 `CAKESHOP` PG 수수료율은 각각 2%다. 결제액과 매입액은 각각 1,000원, 카드·PG 수수료는 각각 20원, 정산 예정금은 960원이어야 한다. 결과가 비어 있거나 상태·금액이 다르면 검증에 실패한 것이다.

## 초기 상태로 다시 실행

같은 조건의 검증을 다시 하려면 백엔드를 끈 뒤 전용 볼륨을 초기화한다.

```bash
docker compose -f ops/load-test/compose.yml down --volumes
```

이 명령은 해당 Compose 프로젝트의 시험 DB 볼륨을 삭제한다. 다시 검증할 때는 전용 DB와 테스트 키 준비부터 실행한다.

## 로컬 결제 모니터링

Docker Compose v2.24.4 이상을 준비한다. 저장소 루트에서 실행한다. 모니터링용 `donworry-load-monitoring` 프로젝트는 별도의 DB 볼륨을 사용한다. 최초 실행 시 테스트 값 다섯 개를 생성하고, 같은 DB 볼륨으로 재기동할 때는 처음 설정한 DB 비밀번호와 서명 키를 사용한다.

```bash
export DONWORRY_LOAD_TEST_DB_PASSWORD="$(openssl rand -hex 24)"
export DONWORRY_HMAC_MASTER_KEY_V1="$(openssl rand -base64 32)"
export DONWORRY_MERCHANT_HMAC_CAKESHOP="$(openssl rand -base64 32)"
export DONWORRY_MONITORING_SCRAPE_PASSWORD="$(openssl rand -hex 24)"
export DONWORRY_GRAFANA_ADMIN_PASSWORD="$(openssl rand -hex 24)"

monitoring() {
  docker compose -f ops/load-test/compose.yml -f ops/load-test/compose.monitoring.yml "$@"
}
monitoring up -d --build
```

[Prometheus 타깃](http://127.0.0.1:19090/targets)에서 `backend:19091`이 `UP`이 될 때까지 기다린다. [Grafana 대시보드](http://127.0.0.1:13000/d/donworry-local-payment)는 사용자 `admin`과 방금 설정한 비밀번호로 연다. 첫 결제 전에 JVM 힙과 DB 풀 사용량이 표시되는지 확인한다.

```bash
printf '%s\n' "$DONWORRY_MERCHANT_HMAC_CAKESHOP" |
  python3 scripts/demo/merchant/merchant_connect.py \
    --base-url http://127.0.0.1:18082 --merchant-code CAKESHOP --payment --wait-captured
```

결제 POST의 HTTP `202`와 서명 조회의 `CAPTURED`를 확인하고, 대시보드가 다음 표본을 받을 때까지 5초 이상 기다린다. 매입이 POST 응답보다 먼저 반영되면 결제 API는 `200`을 반환할 수 있다. 이 경우 매입은 집계되며 `202` 계열의 재현을 위해 새 주문으로 다시 시도할 수 있다.

| 패널 | 확인할 항목 |
| --- | --- |
| HTTP 접수와 자동 매입 지연 | 같은 시각에 `POST /api/payments · 202`와 `결제 접수 → CAPTURED 커밋`이 각각 표시된다. 한 건만 실행했으면 두 값이 그 결제의 요청 지연과 매입 지연이다. |
| HTTP 접수와 자동 매입 건수 | 각 계열의 누적 건수가 1씩 증가한다. |
| HTTP 경로별 요청 수·p95 응답 시간·오류 | POST와 서명 조회의 경로 템플릿이 보인다. 표본이 있어야 지연을 계산할 수 있다. 오류는 4xx·5xx 응답이 집계될 때 나타난다. |
| JVM 힙·GC, DB 풀 사용량 및 획득 대기·연결 획득 p95 | 힙과 풀 사용량은 기동 후 확인할 수 있다. GC 중단·실행 수는 GC 이벤트가 수집된 후 나타난다. |

매입 타이머 `donworry_payment_capture_duration_seconds`는 최초 접수에서 저장한 `payments.created_at`과 첫 자동 매입의 `CAPTURED` 커밋 성공 직후 사이를 측정한다. HTTP 지연은 요청 처리 시간을 별도로 측정한다. 주문·고객 ID, 세션 키, 서명 원문은 수집 라벨에 담지 않는다. [ADR-0088](../../docs/decisions/0088-local-payment-monitoring.md)

호스트에서 앱 포트의 수집 경로가 `401`이고 관리 포트에 연결할 수 없는지 확인한다. 관리망의 인증된 수집은 Prometheus 타깃의 `UP`으로 확인한다.

```bash
curl -sS -o /dev/null -w '%{http_code}\n' http://127.0.0.1:18082/actuator/prometheus
curl --max-time 2 -sS http://127.0.0.1:19091/actuator/prometheus
```

DB 상태와 정산 예정금을 대조할 때는 위 SQL과 함께 `monitoring exec -T mariadb`를 사용한다. 테스트를 끝내려면 `monitoring down`을 실행한다. 초기 시드로 돌아갈 때는 `monitoring down --volumes`로 시험 DB 볼륨을 삭제한다.
