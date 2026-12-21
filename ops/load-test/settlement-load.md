# 정산·환불 혼합 부하 실험 (#10 PR 6, #35)

결제 요청을 넣는 동안 기존 매입의 정산 배치와 전액 환불을 실행한다. 첫 비교에서는 동일한 로컬 앱, 기본 DB 풀, 시험 가맹점과 초기 결제 건수를 유지한다.

## 1. 전용 시험 환경

[로컬 결제 모니터링](README.md#로컬-결제-모니터링)과 같은 방식으로 다섯 개의 시험 환경변수를 준비한다. 각 실험은 새 Compose 프로젝트(새 볼륨)로 시작한다. 이전 프로젝트는 `settlement stop`으로 중지하고 DB와 Prometheus 데이터는 보관한다. 동일한 포트를 사용하므로 동시에 두 프로젝트를 실행할 수 없다.

```bash
export COMPOSE_PROJECT_NAME=donworry-load-settlement-control
settlement() {
  docker compose -f ops/load-test/compose.yml \
    -f ops/load-test/compose.monitoring.yml \
    -f ops/load-test/compose.settlement.yml "$@"
}
settlement up -d --build
```

[Prometheus](http://127.0.0.1:19090/targets)의 `backend:19091`이 UP인지 확인한다. [Grafana](http://127.0.0.1:13000/d/donworry-local-payment)에서 결제·DB 풀·JVM 지표를 연다.

시험 Compose에서만 예약 작업, 정산 배치, 환불 발행과 수신을 켠다. 정산 cron은 한국 시각 5초마다 실행되도록 변경한다. 실제 지급일은 D+3이며, 가맹점별 하루 한 번 지급 원장이 마감되므로 실험마다 새 프로젝트를 사용한다.

## 2. 결제 단독 대조군 (첫 관찰)

실제 서명 결제로 기존 매입 200건을 준비한다. 각 거래의 순정산액은 960원(결제액 1,000원, 수수료 각각 20원)이어야 한다. 기존 매입의 D+3 예정일을 유지하고 환불을 보내지 않는다.

```bash
python3 ops/load-test/settlement-load.py seed /tmp/donworry-35-control --count 200
settlement stop
settlement start
# Prometheus 수집이 UP인 것을 확인한 다음 측정을 시작한다.
python3 ops/load-test/run-payment-baseline.py /tmp/donworry-35-control/load --short
python3 ops/load-test/settlement-load.py verify /tmp/donworry-35-control/fixtures.json
python3 ops/load-test/collect-load-metrics.py /tmp/donworry-35-control/load
```

`--short`는 예열 10초와 초당 1 → 5 → 10건을 각각 30초 유지하는 관찰용 실험이다. 앞뒤 DB 확인과 유휴 관찰까지 포함하면 약 2분 걸린다. 표본이 적으므로 p95와 시계열을 중심으로 보고, 5분 단계와 반복 실행을 사용한 기존 기준선과 수치를 바로 비교하지 않는다.

실행 중 Grafana의 다음 패널에서 변화가 나타난 시간을 기록한다.

- HTTP 경로별 p95 응답 시간
- HTTP 접수와 자동 매입 지연
- DB 풀 사용량 및 획득 대기, DB 연결 획득 p95
- JVM 힙과 GC 중단 시간

## 3. 정산 배치 및 환불 동시 실행

대조군을 중지한 뒤 같은 설정으로 새로운 프로젝트(`donworry-load-settlement-batch`, `donworry-load-settlement-mixed`)를 기동한다. 각각 위와 같은 개수의 기존 결제를 준비한다. 경로는 새 결과 디렉터리로 바꾼다.

`mature`는 격리 DB에서 방금 생성한 시험 주문의 `scheduled_at`만 지정된 미래 시각으로 변경한다. 운영 D+3 계산과 금액 원장은 변경하지 않는다. 90초 이후 다음 5초 경계에 예정금을 만기 처리 대상으로 만든다. `--short` 실행기의 유휴 관찰과 예열을 고려하면 10건/초 구간에 배치가 실행될 예정이다. 실제 시작 시각은 로그와 k6 표본으로 대조한다.

정산 배치만 있는 대조 실험은 환불 명령 없이 실행한다. 혼합 실험에서는 아래 세 작업을 함께 실행한다.

```bash
run=/tmp/donworry-35-mixed
python3 ops/load-test/settlement-load.py seed "$run" --count 200
settlement stop
settlement start
# Prometheus 수집이 UP인 것을 확인한다.
python3 ops/load-test/settlement-load.py mature "$run/fixtures.json" --after 90
python3 ops/load-test/settlement-load.py refund "$run/fixtures.json" --count 20 --before-count 5 --at-due </dev/null &
refund_pid=$!
python3 ops/load-test/run-payment-baseline.py "$run/load" --short
wait "$refund_pid"
python3 ops/load-test/settlement-load.py verify "$run/fixtures.json"
python3 ops/load-test/collect-load-metrics.py "$run/load"
```

`verify`가 미완료를 보고하면 해당 파일의 잔여 건을 기록하고 같은 명령으로 재조회한다. 부하가 끝난 시각부터 2분이 지나도 남으면 적체가 해소되지 않은 것으로 기록한다. 검증은 기존 준비 거래와 그 환불 조정을 대조하고, 결제 실행기는 새로운 결제의 중복·누락·자동 매입과 응답 지연을 대조한다.

```bash
settlement logs --since 10m backend | grep -E 'merchant payout batch:.*scanned=[1-9]'
```

배치 로그의 `cutoff` 및 완료 로그 시각, 대상·성공·실패 가맹점 수를 기록한다. `settlement-report.json`의 지급 완료 시각은 원장에 기록된 UTC 시각이다. `refunds.json`에서 실제 환불 접수 시각과 HTTP 처리 시간을 확인한다.

| 검증 항목 | 기대 결과 |
| --- | --- |
| 결제 단독 | 기존 정산 200건이 SCHEDULED로 남음 |
| 만기 배치 | 환불 없는 기존 정산은 COMPLETED, 지급 원장과 지급 상세 금액 일치 |
| 지급 전 전액 환불 | CANCELED, UNPAID_EXCLUSION, 미회수 0원 |
| 지급 후 전액 환불 | 원 지급 보존, RECOVERY, 후속 지급의 회수 대상 960원 |
| 새 결제 | HTTP 오류, 매입·정산 누락·중복 0건 |

`--before-count 5`는 20건 중 5건을 만기 10초 전에 먼저 요청하고 나머지 15건은 만기 시각에 요청한다. 실제 배치와 환불 중 어떤 작업이 먼저 확정됐는지는 조정 원장의 분류로 확인한다.

## 4. 순간 급증과 지속 부하

각각 새 프로젝트(`donworry-load-settlement-spike`, `donworry-load-settlement-sustain`)로 초기화한다. 정산 대상 기존 매입은 1,000건, 환불 대상은 100건으로 늘린다. 급증 자체의 대조군은 `donworry-load-settlement-spikecontrol`에서 같은 시드 건수와 `--spike`를 사용하고 `mature`와 `refund`를 생략한다. 같은 실험을 반복할 때는 새로운 프로젝트 접미사와 결과 경로를 사용한다.

| 실행 종류 | 예열 및 결제 부하 | 만기 대기 |
| --- | --- | --- |
| `--spike` | 10건/초 30초 예열, 10 → 30 → 60건/초 각 30초, 100건/초 20초 | 142초 |
| `--sustain` | 10건/초 30초 예열, 60건/초 300초, 10건/초 30초 | 105초 |

만기 대기에는 실행기의 15초 유휴 관찰이 포함된다. 급증 실험에서는 100건/초 구간, 지속 실험에서는 60건/초 구간에서 정산을 시작하도록 구성한다. 급증 실험의 60건/초 구간이 모두 정상 처리됐고 결제 단독 대조군에서 일시적인 풀 포화가 관찰되어 지속 부하 역시 60건/초로 선택했다. 실제 겹치는 구간은 기록으로 확인한다.

```bash
run=/tmp/donworry-35-spike
mode=--spike
delay=142
python3 ops/load-test/settlement-load.py seed "$run" --count 1000
settlement stop
settlement start
# Prometheus 수집이 UP인 것을 확인한다.
python3 ops/load-test/settlement-load.py mature "$run/fixtures.json" --after "$delay"
python3 ops/load-test/settlement-load.py refund "$run/fixtures.json" --count 100 --before-count 20 --at-due </dev/null &
refund_pid=$!
python3 ops/load-test/run-payment-baseline.py "$run/load" "$mode"
wait "$refund_pid"
python3 ops/load-test/settlement-load.py verify "$run/fixtures.json"
python3 ops/load-test/collect-load-metrics.py "$run/load"
settlement logs --since 15m backend | grep -E 'merchant payout batch:.*scanned=[1-9]'
```

지속 실험에서 `run=/tmp/donworry-35-sustain`, `mode=--sustain`, `delay=105`로 바꾼다. 급증·지속 모드는 단계별 HTTP 오류율이 10% 이상이거나 k6 누락 반복 수가 목표 반복 수의 10% 이상이면 실행을 중단하도록 설정했다. 단기 시험 중단 기준이며 운영 SLO는 아니다. 중단한 실행의 부분 표본과 복구 결과도 보관한다.

| 측정 파일 | 확인하는 내용 |
| --- | --- |
| `load/report.json`, `load/k6.jsonl` | 단계별 p50/p95/p99, 표본 수, HTTP 코드, 신규 결제·매입·정산 예정금 및 수수료 대조, 마지막 결제 응답 후 미완료 해소 |
| `load/db-backlog.jsonl` | 5초 간격 DB 조회. 저장·미승인·매입 건수, 가장 오래된 PENDING 시간, 만기 정산·환불 미완료, InnoDB 행 잠금 대기 누적 값 |
| `load/monitoring.json` | 5초 간격 Prometheus 표본. DB 풀·CPU·힙·GC, 연결 획득 p95(15초 이동 구간)와 실제 k6 단계별 요약 |
| `settlement-report.json`, `refunds.json` | 지급 원장, 전액 환불·조정 금액, 환불 접수 시각·지연, 미회수액 |

실험 종료 후 같은 프로젝트의 DB에서 `python3 ops/load-test/run-payment-baseline.py "$run/load" --audit-existing`을 실행하면 새 결제 요청을 보내지 않고 기존 HTTP 표본과 DB 거래를 다시 대조한다. `load/audit.json`에 금액·건수 및 미완료 이벤트 발행 기록을 저장한다. 프로젝트를 중지해 둔 경우 MariaDB만 시작해 재대조할 수 있다.

DB 관찰은 별도 MariaDB 클라이언트의 읽기 전용 조회이므로 약간의 부하가 추가된다. 단기 작업은 5초 표본 사이에 끝날 수 있어 원장·배치 로그·k6 원시 지연도 함께 대조한다. 정산된 가맹점의 당일 지급 원장은 그대로 보존한다. 후속 지급 회수 차감·이월과 다른 가맹점 격리는 MariaDB 통합 테스트를 별도로 실행한다.

## 5. 준비 도구 스모크 (2026-12-18)

기준 커밋 `44f61244`의 백엔드 이미지를 빌드했고 시험 DB에서 기존 매입 12건, 만기 배치와 같은 시각의 환불 4건, 신규 k6 결제 53건을 확인했다. 신규 결제는 HTTP 오류·중복·누락·미완료 0건, 원 지급액 11,520원, 회수 대상 3,840원, 만기 정산 미완료 0건이었다. 정산 지급 완료가 환불 수신보다 먼저 이루어져 4건 모두 RECOVERY였다. 지급 만기(UTC 05:27:30) 이후 약 112ms에 지급 완료가 기록됐다. 실제 처리량 기준선은 아직 미측정이다.

[2026-12-21 본 측정 보고서](settlement-2026-12-21.md)에 대조군, 혼합, 급증과 지속 실험을 기록한다.
