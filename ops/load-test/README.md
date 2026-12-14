# 로컬 정상 서명 결제 재현

Docker Compose와 Java 21을 준비한다. 저장소 루트에서 아래 명령을 실행한다. DB는 루프백의 `13307`, 백엔드는 루프백의 `18081`을 사용한다. Compose 프로젝트와 볼륨은 `donworry-load-test`에 속한다.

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
