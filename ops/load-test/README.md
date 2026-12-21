# 로컬 정상 서명 결제 재현

Docker Compose와 Java 21을 준비한다. 저장소 루트에서 아래 명령을 실행한다. DB는 루프백의 `13307`, 백엔드는 루프백의 `18081`을 사용한다. Compose 프로젝트와 볼륨은 `donworry-load-test`에 속한다.

HTTP 응답 시간과 자동 매입 완료 시간을 함께 확인하려면 [로컬 결제 모니터링](#로컬-결제-모니터링)을 사용한다.

정산 배치와 환불을 결제 부하와 함께 측정하려면 [정산·환불 혼합 부하 실험](settlement-load.md)을 참고한다.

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

## k6 첫 로컬 부하 기준선

[이슈 #17](https://github.com/juhwanz/donworry_personal/issues/17)의 실험이다. 정상 서명 결제 `POST /api/payments` 한 경로에서 요청량을 늘리며 HTTP 응답 지연과 자동 매입 지연을 비교한다.

### 첫 실행 조건과 근거

| 조건 | 선택 이유와 결과를 읽는 방법 |
| --- | --- |
| 예열 1분 | 기동 직후의 영향을 줄이기 위해 예열 구간을 단계별 통계에서 제외한다. 예열 뒤에도 응답 시간이나 DB 풀 지표가 크게 변하면 예열 시간을 조정하고 다시 측정한다. |
| 초당 1 → 5 → 10건, 단계당 5분 | [로드맵 #10](https://github.com/juhwanz/donworry_personal/issues/10)에서 정한 요청률을 낮은 단계부터 올려 지연과 적체가 늘어나는 구간을 찾는다. 단계당 목표 표본은 각각 약 300건, 1,500건, 3,000건이다. 300건에서는 p99가 느린 쪽 약 3건에 민감하므로 p95와 실행 간 편차를 함께 본다. |
| 같은 초기 상태에서 3회 | 한 번의 결과가 재현되는지 보기 위해 같은 커밋, 시험 DB 시드, FDS 규칙, 백그라운드 작업 설정으로 반복한다. 부하 전 유휴 구간에 웹훅 예약 작업이 DB 연결을 쓰는 조건도 기록한다. |
| 마지막 POST 이후 최대 2분 관찰 | 처리 중인 결제가 모두 끝날 때까지의 시간을 잰다. 2분 시점에도 처리 중인 결제가 있으면 잔여 건수를 기록한다. 회복 시간을 확인하려고 관찰을 연장할 때는 연장한 시간도 함께 남긴다. |

요청률과 시간은 첫 실험값이다. 운영 목표치와 데스크탑 서버의 처리 한계는 해당 환경의 측정값과 예상 사용량을 바탕으로 정한다. 연속 단계에서 앞 단계의 미완료 건이 다음 단계로 넘어갔다면 이를 기록한다. 어느 요청률에서 적체가 시작됐는지 구분하기 어려우면 해당 단계만 같은 초기 상태에서 다시 실행한다.

### 요청량과 매입 결과 확인

- k6의 `constant-arrival-rate`로 한 번 반복할 때 결제 POST를 한 건 보낸다. 서버의 응답 속도와 독립적으로 요청 시작률을 유지해야 지연이 늘 때 적체가 생기는지 볼 수 있다. 단계별 목표 요청량, 실제 POST 건수, k6가 시작하지 못한 반복 수(`dropped_iterations`)를 각각 기록한다. [Grafana k6 고정 요청률](https://grafana.com/docs/k6/latest/using-k6/scenarios/executors/constant-arrival-rate/) · [누락된 반복](https://grafana.com/docs/k6/latest/using-k6/scenarios/concepts/dropped-iterations/)
- HTTP `200`과 `202`를 집계하고, 매입 완료는 실행분의 주문 ID로 대조한다. 부하 구간에 상태 조회를 섞으면 조회 자체가 부하를 더하므로 대조는 부하 종료 후 진행한다. 고객을 분산해 반복 결제 이력이 FDS 결과에 미치는 영향을 줄이고, `ALLOW` 외 결과와 중복·누락·미완료 건수를 각각 기록한다.
- 요청 대상은 위 모니터링 Compose의 `http://127.0.0.1:18082`로 제한하고 리다이렉트는 따라가지 않는다. 시험용 서명 키는 환경변수로 받아 키와 서명 헤더가 로그와 측정표에 남지 않게 한다.


### 실행과 결과 파일

호스트에 Python 3.11 이상과 k6를 설치한다. 위 [로컬 결제 모니터링](#로컬-결제-모니터링)의 환경변수를 설정하고, 새 시험 DB로 올린 다음 Prometheus의 `donworry` 타깃이 `UP`인지 확인한다. 기준선을 잴 때는 실행기 외의 결제 요청을 멈춘다. 실행기는 시작 전 DB의 결제 건수와 15초 유휴 구간의 DB 풀 획득 건수를 기록한다. 현재 Compose 기본값은 `DONWORRY_SCHEDULING_ENABLED=false`여서 5초 주기의 웹훅 작업을 포함한 Spring 예약 작업이 꺼져 있다.

```bash
mkdir -p /tmp/donworry-k6
python3 ops/load-test/run-payment-baseline.py /tmp/donworry-k6/run-1
```

실행기는 실행 ID를 생성하고 내부적으로 `k6 run --quiet --out json=/tmp/donworry-k6/run-1/k6.jsonl ops/load-test/payment-baseline.js`를 실행한다. 호출한 셸의 `K6_*` 설정은 결과에 영향을 주지 않도록 제거한다. 실행 결과 디렉터리는 새 경로를 사용한다. 준비 상태만 빠르게 확인하려면 별도 시험 실행에서 `--smoke` 옵션을 사용한다. 스모크는 예열 2초와 단계당 3초를 사용한다. 기준선을 반복할 때는 각 실행 전에 초기 시드가 같은 전용 DB로 시작한다.

| 결과 | 확인할 값 |
| --- | --- |
| `k6.jsonl` | 실행기의 원시 HTTP·반복 표본. 키, 서명 헤더, 요청·응답 본문은 포함하지 않는다. |
| `report.json`의 `http`, `payments` | 예열과 각 부하 단계의 요청 수·오류율·HTTP 지연, FDS 결과와 최종 매입 상태. `capture_state_ms`는 같은 주문의 저장 시각부터 DB에 기록된 `CAPTURED` 상태 변경 시각까지의 지연이다. |
| `report.json`의 `recovery`, `capture_commit_timer` | 마지막 POST 응답부터 첫 대조에서 미처리 건이 0건으로 확인되기까지의 관찰 시간과 잔여 건수, 그리고 실행 전후 Prometheus 매입 커밋 타이머의 건수 차이와 평균이다. |

정상 결제 시나리오의 검증에서는 요청마다 `ALLOW`, `CAPTURED`, 완료된 매입과 정산 예정금 한 건씩을 기대한다. HTTP 오류나 정상 경로에서 벗어난 주문이 있으면 결과를 저장하고 종료 상태로 알려준다. p95·p99는 실행별 수치와 표본 수를 함께 비교한다.

[2026-12-14 첫 측정 결과](baseline-2026-12-14.md)에서 세 회차의 지연과 거래 대조 결과를 확인할 수 있다.

## 로컬 결제창과 웹훅

서명 결제와 별도로 [결제창·웹훅 계약](../../docs/decisions/0064-hosted-checkout-and-payment-webhook.md)을 검증한다. 돈워리 앱과 테스트 수신기는 각각 `127.0.0.1:18082`, `127.0.0.1:18083`에서 실행한다. 실제 CakeShop을 함께 확인할 때는 두 앱을 호스트에서 실행해 루프백 주소로 서로 연결한다.

### 전용 환경 기동

기존 [전용 DB와 테스트 키 준비](#전용-db와-테스트-키-준비)의 환경변수 세 개를 생성한다. 이 시나리오에는 아래 전용 Compose 프로젝트와 DB 포트를 사용한다. `/tmp/donworry-checkout`에 실행 설정과 시험 결과를 저장한다.

```bash
mkdir -p /tmp/donworry-checkout
export DONWORRY_MONITORING_SCRAPE_PASSWORD="$(openssl rand -hex 24)"
cat > /tmp/donworry-checkout/compose.yml <<'YAML'
services:
  mariadb:
    ports: !override
      - "127.0.0.1:13321:3306"
YAML

docker compose -p donworry-checkout -f ops/load-test/compose.yml \
  -f /tmp/donworry-checkout/compose.yml up -d --wait mariadb
```

별도 터미널에서 Java 21로 돈워리를 기동한다. 웹훅 예약 작업과 로컬 수신 주소 허용은 이 시험 환경에서 켠다.

```bash
(
  cd backend
  DONWORRY_DB_HOST=127.0.0.1 DONWORRY_DB_PORT=13321 \
  DONWORRY_DB_NAME=donworry_load_test DONWORRY_DB_USER=donworry_load_test \
  DONWORRY_DB_PASSWORD="$DONWORRY_LOAD_TEST_DB_PASSWORD" \
  DONWORRY_PUBLIC_BASE_URL=http://127.0.0.1:15173 \
  ./gradlew --no-daemon bootRun --args='--spring.profiles.active=load-test-monitoring --server.address=127.0.0.1 --server.port=18082 --management.server.address=127.0.0.1 --payment.http.enabled=true --donworry.integration.legacy-import-enabled=true --donworry.scheduling.enabled=true --donworry.payment.webhook.allow-local-targets=true --settlement.completion.enabled=false'
)
```

같은 시험 가맹점 키를 설정한 별도 터미널에서 테스트 수신기를 실행한다.

```bash
python3 ops/load-test/checkout-webhook-receiver.py
```

### 재전송과 단계별 부하

먼저 정상 주문 한 건과 첫 전송 실패 주문 한 건을 각각 실행한다. `webhook`은 즉시 수신하고, `retry-once`는 같은 이벤트의 첫 전송에 HTTP 503을 반환한다. 기본 예약 작업은 5초마다 실행한다.

```bash
(
  set -e
  export DONWORRY_LOAD_TEST_MODE=one
  for webhook_mode in webhook retry-once; do
    export DONWORRY_CHECKOUT_WEBHOOK="$webhook_mode"
    export DONWORRY_LOAD_TEST_RUN_ID="$(openssl rand -hex 16)"
    k6 run --out "json=/tmp/donworry-checkout/$DONWORRY_LOAD_TEST_RUN_ID.jsonl" \
      ops/load-test/checkout-load.js
  done
  curl -fsS http://127.0.0.1:18083/results
)
```

`one` 모드는 매입 뒤 최대 30초 동안 `/results`에서 같은 주문의 서명 조회 결과를 확인한다. 정상 전송과 재전송 모두 `CAPTURED`·승인 완료·1,000원이 일치해야 통과한다. `retry-once`에서는 수신기가 최종 `CAPTURED` 이벤트를 처음 거절하고, 같은 이벤트를 다시 받아 서명 조회까지 성공해야 통과한다. 결과를 확인할 수 없으면 k6는 실패로 종료한다. `always-fail`은 중단 상태를 관찰하기 위해 웹훅을 계속 거절하므로 k6에서 수신 성공을 검사하지 않는다. 같은 결제의 상태가 여러 번 알림으로 오면 서명 조회 건수가 완료 주문 건수를 넘을 수 있다.

부하를 넣기 전 유휴 구간을 관찰한다. 다른 결제 트래픽 없이 스크레이프 사이에 15초를 두고 `hikaricp_connections_acquire_seconds_count`의 차이를 기록한다.

```bash
for sample in before after; do
  curl -fsS -u "prometheus:$DONWORRY_MONITORING_SCRAPE_PASSWORD" \
    http://127.0.0.1:19091/actuator/prometheus > "/tmp/donworry-checkout/idle-$sample.prom"
  if [ "$sample" = before ]; then sleep 15; fi
done

export DONWORRY_LOAD_TEST_RUN_ID="$(openssl rand -hex 16)"
export DONWORRY_LOAD_TEST_MODE=measure
export DONWORRY_CHECKOUT_WEBHOOK=webhook
k6 run --out "json=/tmp/donworry-checkout/$DONWORRY_LOAD_TEST_RUN_ID.jsonl" \
  ops/load-test/checkout-load.js
```

예열 15초 뒤 초당 1 → 5 → 10건을 각 30초간 시작한다. `smoke`는 예열 2초와 단계당 3초를 사용한다. 결과 조회 간격은 0.5초이고 최대 10초 동안 기다린다. 원시 결과에서 `scenario`별로 `checkout_orders_captured`와 `http_reqs`를 합산해 단계 길이로 각각 나눈다. 단계 끝에 시작한 주문이 종료 유예 시간에 완료되어도 시작한 단계에 집계한다. 지연·오류는 고정 경로 이름 `session_create`, `checkout_open`, `checkout_submit`, `checkout_result`로 구분한다. 테스트 수신기의 서명 조회와 돈워리의 웹훅 발송은 `/results`로 각각 대조한다. 다음 실행은 새 실행 ID를 사용한다.

k6는 시작과 매입 확인에 표본을 하나씩 기록한다. 두 표본 수가 다르면 `checkout_order_completion_balance` 임계값이 실패한다. 단계별 미완료 건수는 `checkout_orders_started`에서 `checkout_orders_captured`를 뺀 값으로 계산한다. `checkout_orders_incomplete`에는 결제 함수가 실패를 반환한 주문만 포함되므로, 단계의 종료 유예 시간에 끊긴 주문은 시작·완료 건수 차이로 확인한다.

계속 실패할 때의 중단은 기존 MariaDB 통합 테스트가 한도 직전의 세션으로 재현한다. 다음 예약 주기에 재전송하지 않는지, `donworry.payment.webhook.abandoned`가 한 번 증가하는지 확인한다.

```bash
cd backend
./gradlew mariaDbTest --tests '*PaymentWebhookMariaDbTests'
```

관리 포트의 Prometheus 노출명은 `donworry_payment_webhook_abandoned_total`이다. 중단 시 앱 로그의 `결제 웹훅 재전송 중단`과 전용 DB의 `notify_attempts > 0 AND next_notify_at IS NULL`을 대조할 수 있다.

### 실제 CakeShop 주문 확인

CakeShop은 별도 전용 MariaDB에 Flyway를 적용한 뒤 그 저장소의 `seed-local.sql`과 문서의 샘플 계정을 사용한다. CakeShop에 같은 시험용 가맹점 키와 `PAYMENT_GATEWAY=own`, `DONWORRY_PAYMENT_ENABLED=true`, `DONWORRY_PAYMENT_BASE_URL=http://127.0.0.1:18082`, `DONWORRY_PAYMENT_SHOP_BASE_URL=http://127.0.0.1:18080`을 주입한다. 호스트 루프백의 18080 포트에서 앱을 시작한다.

돈워리 프론트는 15173에서 실행하고 `/api` 요청을 18082로 넘긴다. 기존 개발 Vite 설정과 포트가 다르므로 이 시험에만 쓸 설정을 준비한다.

```bash
cat > /tmp/donworry-checkout/vite.config.mjs <<'JS'
export default {
  server: {
    host: '127.0.0.1',
    port: 15173,
    strictPort: true,
    proxy: { '/api': 'http://127.0.0.1:18082' },
  },
}
JS
cd frontend
npm run dev -- --config /tmp/donworry-checkout/vite.config.mjs
```

CakeShop의 상품 → 주문서 → 돈워리 안전결제 → 모의 카드 제출 → 주문 상세로 이동한다. 브라우저에서 표시된 상태와 금액, 돈워리 최종 상태, CakeShop의 `donworry webhook` 수신 결과를 함께 확인한다. 서명 재조회 뒤 `UNCHANGED`이면 해당 시점의 주문 상태가 조회 결과와 이미 일치했다는 뜻이다.

[2026-12-15 결제창·웹훅 측정 결과](checkout-2026-12-15.md)에서 단계별 요청과 거래 대조를 확인할 수 있다.

## 결제 중복·FDS·서버 재시작

[#22](https://github.com/juhwanz/donworry_personal/issues/22)의 [기준선과 재측정 결과](payment-failure-2026-12-15.md)에 대응하는 절차다. [결제창 전용 환경](#전용-환경-기동)처럼 새 MariaDB 볼륨과 시험 가맹점 키를 준비하고, 백엔드는 `127.0.0.1:18082`, 웹훅 수신기는 `127.0.0.1:18083`에 띄운다. 합성 계정과 시험 키를 사용한다.

### 중복·FDS·직원 판정

재시작할 때 백엔드 프로세스만 정확히 고를 수 있도록 `bootRun` 대신 `cd backend && ./gradlew bootJar`로 패키징한 뒤 별도 터미널에서 다음처럼 실행한다. DB 접속값과 시험 가맹점 키는 앞 절과 동일한 환경변수로 주입한다. DB 호스트와 포트가 시험용인지 먼저 확인한다.

```bash
export DONWORRY_SCHEDULING_ENABLED=true AI_SERVER_ENABLED=false
java -jar "$DONWORRY_TEST_JAR" \
  --server.address=127.0.0.1 --server.port=18082 \
  --payment.http.enabled=true --donworry.integration.legacy-import-enabled=true \
  --settlement.completion.enabled=false --donworry.payment.webhook.allow-local-targets=true
```

별도 터미널에서 수신기를 먼저 켜고, Flyway가 만든 합성 계정 `staff_test`의 비밀번호를 `DONWORRY_ISSUE22_STAFF_PASSWORD`에 넣는다. 실행마다 새 `--run`을 지정하고 출력의 주문 참조를 DB 조회에 사용한다.

```bash
python3 ops/load-test/payment-failure-check.py default-error-route
run_id="i22-$(openssl rand -hex 6)"
python3 ops/load-test/payment-failure-check.py duplicates --run "$run_id"
python3 ops/load-test/payment-failure-check.py fds --run "$run_id"
```

중복 요청은 각 경로의 정상 응답과 `503 PAYMENT_PROCESSING_UNAVAILABLE`을 집계한다. 그 밖의 응답과 연결 오류는 실패로 처리한다. 결제창은 동시 제출 직후와 매입이 끝난 뒤 새로고침한 상태에서 각각 다시 제출해 상태를 확인한다.

기본 DB 풀에서 서명 결제 동시 요청의 예외를 대조할 때는 풀 설정을 그대로 두고 매 묶음에 새 `--run`을 지정한다. 시험 앱에 `--logging.level.org.springframework.web.servlet.mvc.method.annotation.ExceptionHandlerExceptionResolver=DEBUG`를 추가하면 응답을 반환한 예외 처리 메서드와 예외 타입을 확인할 수 있다. 응답 분포를 기록한 뒤 주문별 결제·매입·정산 예정 건수를 아래 SQL로 대조한다. 동일 키 요청에서 확인한 FDS 교착과 1차 DB 풀 고갈은 [#31](https://github.com/juhwanz/donworry_personal/issues/31)에서 추적한다.

결제와 결제창의 결과 조회는 HTTP `200`인 `PENDING`에서만 반복한다. 조회 중 HTTP 오류나 예상과 다른 최종 상태를 만나면 실패로 처리한다. 각 조회에 남은 대기 시간만 사용해 최대 20초 동안 확인한다.

보류는 같은 합성 고객·카드·기기로 60만 원 결제를 세 번 보내 만든다. 세 번째에 고액 30점과 단시간 반복 30점이 합산된다. 거절 고객은 첫 결제 후 카드와 기기를 모두 바꿔 고액 30점과 신규 카드·기기 각 25점을 합산한다. 결제창으로도 거절을 확인한다.

보고서가 완성되면 `fds` 실행이 출력한 `accept-3`과 `void-3`의 사건 ID로 각각 판정한다. 정상일 때 해당 사건은 각각 `CAPTURED`, `VOIDED`로 끝나고 인계는 한 행씩 남는다.

```bash
python3 ops/load-test/payment-failure-check.py decision --case-id "$accept_case" --decision ACCEPT
python3 ops/load-test/payment-failure-check.py decision --case-id "$void_case" --decision REJECT
```

ERROR 흐름은 요청이 없는 상태에서 백엔드에 `--fds.demo-error.enabled=true`를 추가해 재기동하고 실행한다. `error`에서는 최초 평가와 재평가를 모두 오류로 만들어 수동 검토에 남는지 확인한다. `error-recovered`에서는 최초 평가에만 오류를 넣어 재평가가 `ALLOW`로 끝나고 결제가 `CAPTURED`까지 가는지 확인한다. 두 경로 모두 재평가 재요청에서 같은 복구 ID와 완료 시각을 돌려받고, DB에는 최초 평가와 재평가가 한 행씩 있어야 한다. 실행 후 앱을 기본값으로 다시 띄운다.

```bash
python3 ops/load-test/payment-failure-check.py error
python3 ops/load-test/payment-failure-check.py error-recovered
```

### 부하 중 강제 종료와 이벤트별 중단 지점

부하를 보내는 동안 별도 터미널에서 시험 백엔드 PID의 실행 명령이 위 JAR인지 확인하고, 부하 시작 9초 뒤 `kill -KILL "$backend_pid"`을 실행한다. DB와 수신기는 계속 실행한다. k6를 멈추고 즉시 장부와 결제 상태를 읽는다. 종료 직후 이 실행에 속한 미완료 장부가 0건이면 새 실행 ID로 다시 시도한다. 같은 JAR과 설정으로 재기동하고 8초 뒤 동일 쿼리를 실행한다.

```bash
export DONWORRY_LOAD_TEST_MODE=restart
export DONWORRY_LOAD_TEST_RUN_ID="$(openssl rand -hex 16)"
k6 run --out "json=/tmp/donworry-$DONWORRY_LOAD_TEST_RUN_ID.jsonl" ops/load-test/payment-baseline.js
```

재시작 타이밍을 특정해야 하는 별도 실행은 Java 21 JDK의 `jdb`로 시험 앱에만 붙인다. 앱을 시작할 때 `java -agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=127.0.0.1:15022 -jar …`로 실행하고, `jdb -attach 127.0.0.1:15022`에서 아래 중단점을 하나씩 건다. 행 번호는 `f0b36e84` 기준이다. 중단점에서 프로세스를 강제 종료하고, 디버거 없이 다시 기동해 장부와 관련 업무 상태를 읽는다. 각 실행은 새 합성 주문이나 아직 판정하지 않은 사건을 사용한다.

| 확인할 상태 | 중단점 | 중단점을 건 뒤 실행 |
| --- | --- | --- |
| 매입 요청 전달 | `stop at com.donworry.settlement.listener.CaptureRequestedListener:17` | 정상 서명 결제 |
| 매입 완료 전달 | `stop at com.donworry.payment.listener.CaptureCompletedListener:17` | 정상 서명 결제 |
| 보류 이벤트가 사건 생성 전에 중단 | `stop at com.donworry.investigation.listener.PaymentHeldListener:22` | 세 번째 고액 결제 |
| 사건은 있으나 보고서 요청 전 중단 | `stop at com.donworry.investigation.service.InvestigationAfterCommitListener:26` | 세 번째 고액 결제 |
| 이미 저장된 보고서가 생성 중 중단 | `stop at com.donworry.investigation.report.service.FixedReportRunner:38` | 세 번째 고액 결제 |
| 직원 판정 커밋 후 금융 조치 호출 전 중단 | `stop at com.donworry.investigation.service.InvestigationAfterCommitListener:44` | 담당 직원이 판정 |
| 웹훅 HTTP 응답 뒤 발송 결과 기록 전 중단 | `stop at com.donworry.payment.service.PaymentSessionNotifier:145` | 첫 전송을 실패시키는 결제창 주문 |

웹훅은 `python3 ops/load-test/payment-failure-check.py webhook --run "$run_id"`로 첫 전송을 실패시킨다. 세션에 `notify_attempts=1`이 기록되는 순간 백엔드를 강제 종료한다. 다시 기동하고 수신기의 `GET /results`에서 같은 이벤트 ID가 두 번 도착했고 서명 조회로 확인한 주문이 `CAPTURED`인지 대조한다.

### 이벤트가 기록되기 전에 중단된 결제 재요청

시험 가맹점 [연결 확인](#정상-결제-한-건-실행)을 마친 뒤, 로컬 앱의 디버거에서 `PaymentRequestFlowService`에 아래 두 중단점을 각각 건다. 각 실행에 새 시험 주문과 새 요청 파일을 사용한다. 행 번호는 백엔드 `f0b36e84` 기준이다.

| 요청 단계 | 중단점 |
| --- | --- |
| `RECEIVED` · 요청 접수 직후 | `stop at com.donworry.payment.service.PaymentRequestFlowService:21` |
| `EVALUATED` · FDS 평가 저장 뒤, 승인 호출 전 | `stop at com.donworry.payment.service.PaymentRequestFlowService:40` |

```bash
request_dir="$(mktemp -d)"
run_id="i22-$(openssl rand -hex 6)"
python3 ops/load-test/payment-failure-check.py interrupt-submit --run "$run_id" \
  --request-file "$request_dir/request.json"
```

도구는 요청 본문과 멱등 키를 파일에 적은 뒤 시험 결제를 보낸다. 중단점에서 시험 백엔드를 강제 종료한다. 최초 HTTP 요청은 연결이 끊기고, 요청 파일은 재요청에 쓴다. DB에서 출력된 주문 참조의 결제 ID·`processing_stage`·미완료 이벤트 수를 확인한다. 이 시험에서는 재기동할 때도 예약 작업을 끈다. 재요청 전의 미승인 `PENDING`을 대조하고, 아래 명령에 해당 결제 ID를 전달한다.

```bash
python3 ops/load-test/payment-failure-check.py retry --request-file "$request_dir/request.json" \
  --payment-id "$payment_id"
```

도구는 재요청 전 주문 참조와 미승인 `PENDING` 상태를 확인하고, 기존 본문과 키로 동일 결제 ID가 반환돼 `CAPTURED`가 될 때까지 조회한다. 아래 SQL로 평가·매입·정산 예정이 각각 한 행인지 확인한다.

### 미승인 결제 자동 재개 시험

[#30](https://github.com/juhwanz/donworry_personal/issues/30)의 두 중단 지점을 검증할 때는 테스트 백엔드를 예약 작업이 꺼진 상태에서 각각 다음 위치에 멈춘다. 줄 번호는 빌드에 사용한 `PaymentRequestFlowService.java`에서 확인한다.

| 중단 단계 | 멈추는 위치 |
| --- | --- |
| `RECEIVED` | `submit`의 `admission.admit` 반환 직후, `resume` 호출 전 |
| `EVALUATED` | `resume`의 평가 저장 완료 후, `processing.authorize` 호출 전 |

각 단계에서 `interrupt-submit`으로 새 결제를 보내고, 시험 백엔드를 강제 종료한다. 아래 쿼리로 원래 결제 ID, 최초 평가 UUID, 요청 단계, 미승인 `PENDING` 상태를 기록한다. 이어서 같은 DB를 사용해 예약 작업을 켜고 백엔드를 다시 띄운다. 가맹점 POST 재전송 없이 기존 결제가 `CAPTURED`에 도달하고 승인·평가·매입·정산 예정이 한 건씩인지 쿼리를 다시 실행해 확인한다.

```sql
SET @payment_id = 1;
SELECT r.payment_id, r.processing_stage, p.status, r.evaluation_request_id,
       r.evaluation_id, r.auto_recovery_attempts,
       p.authorization_ref IS NOT NULL AS authorized,
       (SELECT COUNT(*) FROM fds_evaluations f WHERE f.payment_id = p.payment_id) AS evaluations,
       (SELECT COUNT(*) FROM captures c WHERE c.payment_id = p.payment_id) AS captures,
       (SELECT COUNT(*) FROM settlements s
        WHERE s.payment_id = p.payment_id AND s.status = 'SCHEDULED') AS scheduled_settlements
FROM payment_requests r
JOIN payments p ON p.payment_id = r.payment_id
WHERE p.payment_id = @payment_id;
```

자동 처리가 중단된 미승인 요청은 다음 쿼리로 확인한다. 시도 횟수는 가맹점 POST와 별개다.

```sql
SELECT p.payment_id, r.processing_stage, r.created_at,
       r.auto_recovery_attempts, r.auto_recovery_next_attempt_at
FROM payment_requests r
JOIN payments p ON p.payment_id = r.payment_id
WHERE p.status = 'PENDING' AND p.authorization_ref IS NULL
  AND r.processing_stage IN ('RECEIVED', 'EVALUATED')
  AND (r.created_at <= UTC_TIMESTAMP(6) - INTERVAL 10 MINUTE
       OR r.auto_recovery_attempts >= 3
       OR (r.auto_recovery_attempts > 0 AND r.auto_recovery_next_attempt_at IS NULL))
ORDER BY r.created_at, r.request_id;
```

### 대조 SQL

부하 테스트 DB에서 다음 읽기 쿼리를 실행한다. `@prefix`는 검증 도구가 출력한 실행 ID에 `-`를 붙인 값 또는 `K6-<DONWORRY_LOAD_TEST_RUN_ID>-`로 바꾼다. 미완료 장부는 이 접두사로 찾은 결제·사건·인계에서 결제 생성 이후 발행된 행을 센다. 연결된 결제가 여러 건인 사건의 같은 장부 행도 한 번만 집계한다. 리눅스 컨테이너의 Flyway 장부 이름은 대문자 `EVENT_PUBLICATION`이다.

```sql
SET @prefix = 'i22-실행ID-';
SET time_zone = '+00:00';
SELECT p.order_ref, p.payment_id, p.status, p.amount, p.decline_code,
       (SELECT COUNT(*) FROM captures c WHERE c.payment_id = p.payment_id) AS captures,
       (SELECT COUNT(*) FROM settlements s WHERE s.payment_id = p.payment_id) AS settlements,
       (SELECT SUM(s.settlement_amount) FROM settlements s WHERE s.payment_id = p.payment_id) AS net_amount
FROM payments p
WHERE p.order_ref LIKE CONCAT(@prefix, '%')
ORDER BY p.order_ref, p.payment_id;

SELECT p.order_ref, f.result, f.risk_score, f.error_code,
       f.original_evaluation_request_id IS NOT NULL AS reevaluated,
       cp.case_id, d.decision, h.action_type, h.status AS handoff_status
FROM payments p
LEFT JOIN fds_evaluations f ON f.payment_id = p.payment_id
LEFT JOIN case_payments cp ON cp.payment_id = p.payment_id
LEFT JOIN payment_decisions d ON d.case_payment_id = cp.case_payment_id
LEFT JOIN action_handoffs h ON h.decision_id = d.decision_id
WHERE p.order_ref LIKE CONCAT(@prefix, '%')
ORDER BY p.order_ref, f.evaluation_id;

WITH run_targets AS (
    SELECT p.payment_id, cp.case_id, h.handoff_id, p.created_at
    FROM payments p
    LEFT JOIN case_payments cp ON cp.payment_id = p.payment_id
    LEFT JOIN payment_decisions d ON d.case_payment_id = cp.case_payment_id
    LEFT JOIN action_handoffs h ON h.decision_id = d.decision_id
    WHERE p.order_ref LIKE CONCAT(@prefix, '%')
), pending_events AS (
    SELECT ID, SUBSTRING_INDEX(EVENT_TYPE, '.', -1) AS event_type,
           LISTENER_ID, STATUS, COMPLETION_ATTEMPTS, PUBLICATION_DATE,
           JSON_VALUE(SERIALIZED_EVENT, '$.paymentId') AS payment_id,
           JSON_VALUE(SERIALIZED_EVENT, '$.caseId') AS case_id,
           JSON_VALUE(SERIALIZED_EVENT, '$.handoffId') AS handoff_id
    FROM EVENT_PUBLICATION
    WHERE COMPLETION_DATE IS NULL
)
SELECT e.ID, e.event_type, e.LISTENER_ID, e.STATUS, e.COMPLETION_ATTEMPTS,
       e.payment_id, e.case_id, e.handoff_id
FROM pending_events e
WHERE EXISTS (
    SELECT 1 FROM run_targets t
    WHERE e.PUBLICATION_DATE >= t.created_at
      AND (t.payment_id = e.payment_id OR t.case_id = e.case_id OR t.handoff_id = e.handoff_id)
)
ORDER BY e.PUBLICATION_DATE;

SELECT pr.processing_stage, COUNT(*) AS pending_without_authorization
FROM payments p LEFT JOIN payment_requests pr ON pr.payment_id = p.payment_id
WHERE p.order_ref LIKE CONCAT(@prefix, '%') AND p.status = 'PENDING'
  AND p.authorization_ref IS NULL
GROUP BY pr.processing_stage;

SELECT cp.payment_id, cp.case_id, r.report_id, r.report_version,
       r.evidence_version, r.status, r.completed_at
FROM case_payments cp LEFT JOIN ai_reports r ON r.case_id = cp.case_id
WHERE cp.payment_id IN (SELECT payment_id FROM payments WHERE order_ref LIKE CONCAT(@prefix, '%'));

SELECT order_ref, payment_id, notified_status, notify_attempts, notify_event_id,
       next_notify_at IS NOT NULL AS retry_scheduled
FROM payment_sessions WHERE order_ref LIKE CONCAT(@prefix, '%');
```
