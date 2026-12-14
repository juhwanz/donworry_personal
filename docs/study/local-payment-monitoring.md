# 결제 한 건으로 읽는 로컬 모니터링

[공부 노트 목차](README.md) · [PR #14](https://github.com/juhwanz/donworry_personal/pull/14)

가맹점이 결제를 보내면 서버는 HTTP로 답한다. 처리가 진행 중이면 가맹점은 최종 매입 결과를 나중에 조회할 수 있다. 이번 PR은 HTTP 요청 처리와 자동 매입에 걸린 시간을 한 화면에서 볼 수 있게 만든 작업이다. 처음 읽을 때는 결제 한 건을 기준으로 보면 된다. 예상 15분.

- [ ] HTTP 응답을 받는 시점과 `CAPTURED`가 DB에 확정되는 시점을 말할 수 있다.
- [ ] Micrometer, Actuator, Prometheus, Grafana가 숫자 하나를 어떻게 화면에 띄우는지 설명할 수 있다.
- [ ] 요청 건수, 초당 요청 수, 최대 지연, p95를 구분할 수 있다.
- [ ] 수집 포트의 접근이 어디에서 제한되고, 매입 지표가 언제 한 번 기록되는지 설명할 수 있다.

## 1. 접수 응답과 매입 완료는 언제 일어날까

`POST /api/payments`는 가맹점이 결제를 요청할 때 호출하는 주소다. 결제 처리가 진행 중이면 서버는 `202 Accepted`를 반환한다. **승인**은 카드 결제를 진행할 수 있는지 확인하는 단계다. **매입**은 승인된 거래를 정산할 수 있도록 확정하는 단계다. 정상 자동 매입 경로에서는 정산 모듈이 매입을 처리한 뒤 완료 통지를 보낸다. 결제 모듈은 그 통지를 받아 상태를 `CAPTURED`로 저장한다. 가맹점은 `GET /api/payments/{paymentId}`로 현재 상태를 조회할 수 있다. [결제 HTTP 코드](../../backend/src/main/java/com/donworry/payment/controller/PaymentHttpController.java) · [매입 완료 리스너](../../backend/src/main/java/com/donworry/payment/listener/CaptureCompletedListener.java)

**커밋**은 한 묶음의 DB 변경을 확정하는 순간이다. 중간에 실패해 변경을 취소하는 것을 **롤백**이라고 한다. PR에서는 최초 `PENDING` 행을 만들 때 저장한 `payments.created_at`부터 첫 자동 매입의 `CAPTURED` 커밋 직후까지의 시간을 잰다. HTTP 응답 시간은 그 POST 요청의 처리가 시작해서 끝날 때까지 잰다. [최초 접수 코드](../../backend/src/main/java/com/donworry/payment/service/PaymentRequestTransactionService.java) · [매입 타이머](../../backend/src/main/java/com/donworry/payment/service/PaymentCaptureMetrics.java)

| PR에서 실제로 본 한 건 | 걸린 시간 |
| --- | --- |
| POST 요청 처리 시작 → HTTP `202` 응답 | 327.8 ms |
| 최초 `PENDING` 저장 시각 → `CAPTURED` 커밋 직후 | 174.8 ms |

두 구간은 시작점이 다르고 처리 시간이 겹칠 수 있다. 두 수치를 빼서 큐에서 기다린 시간을 계산할 수 없다. 대시보드의 접수 계열은 `202`만 센다. 매입 결과가 POST 응답을 만들기 전에 반영되면 POST는 `200`을 반환할 수 있고, 이때는 자동 매입 건수만 증가한다. 두 건수는 각각 어떤 조건에서 증가하는지 먼저 보고 읽는다. [HTTP 분기](../../backend/src/main/java/com/donworry/payment/controller/PaymentHttpController.java) · [대시보드 쿼리](../../ops/load-test/monitoring/grafana/dashboards/local-payment.json)

## 2. 앱에서 잰 숫자가 그래프에 뜨기까지

**지표(metric)**는 시스템 상태를 숫자로 표현한 값이다. 결제 처리 시간, 받은 요청 수, 사용 중인 DB 연결 수가 이번 PR의 지표다. 같은 지표를 시각별로 쌓으면 **시계열**이 된다.

| 구성 요소 | 이 PR에서 맡은 일 |
| --- | --- |
| Micrometer | Java 앱 안에서 횟수나 시간을 기록한다. 커스텀 매입 시간은 `Timer.record(...)`로 기록한다. |
| Spring Boot Actuator | 앱이 기록한 숫자를 `/actuator/prometheus` HTTP 주소에서 읽을 수 있게 내보낸다. |
| Prometheus | 5초마다 `backend:19091/actuator/prometheus`에 요청해 그 시점의 숫자를 저장한다. 이 주기적 읽기를 **스크레이프**라고 한다. |
| Grafana | Prometheus에 저장된 값을 질의하고 그래프로 그린다. 패널 하나마다 어떤 숫자를 그릴지 쿼리가 들어 있다. |

예를 들어 매입이 끝나자마자 Java 타이머의 건수는 1 올라간다. Prometheus가 다음으로 읽을 때 그 증가를 저장하고, Grafana가 데이터를 다시 조회하면 화면에 보인다. 커밋 직후 앱이 종료돼 다음 수집 전에 메모리 지표가 사라질 수 있다. 특정 결제의 최종 상태는 DB나 결제 조회 응답에서 확인한다. [Spring Boot 지표 문서](https://docs.spring.io/spring-boot/reference/actuator/metrics.html) · [수집 설정](../../ops/load-test/monitoring/prometheus.yml) · [Grafana 데이터 소스](https://grafana.com/docs/grafana/latest/datasources/prometheus/)

### 실무에서 한 세트로 쓰는 이유

Spring Boot 앱을 운영할 때는 이 조합으로 **측정 → 공개 → 수집·저장 → 시각화**를 연결할 수 있다. 예를 들어 “결제 API가 느려졌다”는 보고를 받으면 Grafana에서 응답 시간이 오른 시점을 찾고, 같은 시간대의 요청량과 DB 연결 대기를 본다. 요청량과 대기가 함께 늘었다면 DB 연결을 얻는 데 시간이 걸렸는지부터 조사해 볼 수 있다.

DonWorry는 HTTP·JVM·DB 풀 지표에 자동 매입 시간을 더했다. 가맹점이 받는 HTTP 응답 시간과 결제 상태가 `CAPTURED`로 확정될 때까지의 시간을 같은 대시보드에서 확인한다. [대시보드 구성](../../ops/load-test/monitoring/grafana/dashboards/local-payment.json)

## 3. 처음 보는 대시보드 숫자 읽기

| 용어 | 화면에서 읽는 법 |
| --- | --- |
| 카운터(counter)와 초당 요청 수 | 카운터는 앱 기동 후 쌓인 횟수다. 예를 들어 관측값이 10초 동안 100에서 130으로 늘었다면 평균은 초당 3건이다. PromQL의 `rate()`가 이런 증가 속도를 구한다. |
| 게이지(gauge) | 그 순간의 크기다. 예를 들어 현재 사용 중인 DB 연결이 2개에서 5개로 늘었다가 1개로 줄 수 있다. |
| 타이머(timer)와 히스토그램(histogram) | 타이머는 걸린 시간과 측정 건수를 기록한다. 히스토그램을 켜면 `100 ms 이하`, `300 ms 이하`처럼 시간 구간별로 횟수를 모은다. |
| 최대값과 p95 | 최대값은 가장 큰 관측값이다. p95가 약 300 ms라면 같은 구간에서 약 95%가 300 ms 안에 끝났다는 뜻이다. 이 대시보드는 시간 구간별 횟수로 p95를 추정한다. |

상단 결제 지연 패널은 최근 1분에 수집된 최대값을 보여 준다. 그 아래의 HTTP 경로별 지연 패널이 p95를 보여 준다. 한 번만 요청하면 경로의 누적 건수와 지연 최대값은 볼 수 있어도, `rate()`로 계산하는 패널에는 값이 아직 없을 수 있다. [Prometheus 지표 유형](https://prometheus.io/docs/concepts/metric_types/) · [PromQL 함수](https://prometheus.io/docs/prometheus/latest/querying/functions/) · [대시보드 쿼리](../../ops/load-test/monitoring/grafana/dashboards/local-payment.json)

**라벨(label)**은 시계열을 나눠 보는 분류값이다. 예를 들어 `method=POST`, `status=202`, `uri=/api/payments`로 접수 요청을 골라 볼 수 있다. 조회의 `uri`는 `/api/payments/{paymentId}`처럼 경로 템플릿으로 묶는다. 결제 ID를 라벨로 붙이면 결제 건마다 새 시계열이 생겨 저장·조회 부담이 늘어난다. 이 PR의 자동 매입 타이머에는 결제·주문·고객 ID나 세션 키를 태그로 달지 않는다. [Prometheus 데이터 모델](https://prometheus.io/docs/concepts/data_model/) · [매입 타이머](../../backend/src/main/java/com/donworry/payment/service/PaymentCaptureMetrics.java)

HTTP가 느릴 때 함께 볼 숫자도 있다.

- **JVM 힙과 GC** · JVM은 Java를 실행하는 프로그램이다. 힙은 실행 중 객체를 두는 메모리 영역이고, GC는 더 이상 쓰지 않는 객체의 메모리를 회수하는 과정이다. 힙 사용량과 GC 때문에 실행이 멈춘 시간을 HTTP 지연과 같은 시간대에서 비교한다.
- **HikariCP 커넥션 풀** · DB 연결을 매번 새로 만들지 않고 여러 연결을 만들어 두고 빌려 쓰는 구조다. 사용 중인 연결 수가 최대에 가깝고 획득 대기 중인 스레드나 획득 p95가 함께 오르면, 요청이 DB 연결을 기다렸는지 조사할 근거가 된다. [대시보드 쿼리](../../ops/load-test/monitoring/grafana/dashboards/local-payment.json)

## 4. 코드에서 확인할 두 가지 경계

**언제 측정하는가.** `PaymentCaptureService.complete()`는 자동 매입 경로에서 결제가 처음 `CAPTURED`로 바뀔 때만 `recordAfterCommit()`을 호출한다. 이 함수는 타이머를 즉시 늘리는 대신 커밋이 성공했을 때 실행할 작업을 등록한다. 같은 완료가 재전달되면 이미 `CAPTURED`인 상태를 확인하고 새 표본을 추가하지 않는다. 테스트는 커밋 전에는 0건, 커밋 뒤에는 1건, 롤백이면 0건인지 확인한다. [상태 전이 코드](../../backend/src/main/java/com/donworry/payment/service/PaymentCaptureService.java) · [타이머 테스트](../../backend/src/test/java/com/donworry/payment/service/PaymentCaptureServiceTests.java)

**누가 읽을 수 있는가.** Docker Compose는 로컬 앱, 시험 DB, Prometheus, Grafana를 한 구성으로 띄운다. 앱은 내 컴퓨터에서만 접근할 수 있는 `127.0.0.1:18082`에서 결제 요청을 받는다. 관리 포트 `19091`에는 Compose 내부에서 Prometheus가 접근한다. Spring의 `load-test-monitoring` 프로파일은 로컬 모니터링에 필요한 설정을 켜는 이름이다. `SecurityConfig`는 관리 포트의 정확한 `GET /actuator/prometheus`에서만 Prometheus 수집 계정을 허용한다. 수집 계정은 HTTP Basic 인증으로 이름과 비밀번호를 보내고, 비밀번호는 실행할 때 주입한다. [Compose 구성](../../ops/load-test/compose.monitoring.yml) · [수집 권한 코드](../../backend/src/main/java/com/donworry/identity/security/SecurityConfig.java) · [권한 통합 테스트](../../backend/src/test/java/com/donworry/identity/security/MonitoringSecurityMariaDbTests.java)

## CI 로그에서 배운 것

CI는 PR에 올라간 코드를 GitHub 러너에서 빌드하고 테스트하는 자동 검사다. 이 PR에서는 두 종류의 실패가 있었다.

- **Maven Central의 `429`** · Gradle이 라이브러리를 내려받다가 요청 한도에 걸려 테스트 시작 전에 멈췄다. 같은 커밋의 실패한 잡을 재실행해서 통과했다.
- **`PaymentHeldListenerTests` 타임아웃** · 첫 비동기 통지로 결제가 사건에 연결된 기록은 보였지만, 별도의 발행 완료 기록이 저장되기 전에 같은 통지를 다시 보낼 수 있었다. 첫 발행 완료를 확인하고 두 번째 통지를 보내도록 테스트를 고쳤다. 두 번 처리해도 결제가 한 번만 연결되는 기존 검사는 그대로 수행한다. [HELD 재전달 테스트](../../backend/src/test/java/com/donworry/investigation/listener/PaymentHeldListenerTests.java) · [최종 CI 결과](https://github.com/juhwanz/donworry_personal/actions/runs/49229528242)

## 직접 확인해 보기

1. [로컬 모니터링 실행 문서](../../ops/load-test/README.md#로컬-결제-모니터링)에 따라 전용 환경을 띄운다. [Prometheus 타깃 화면](http://127.0.0.1:19090/targets)에서 `backend:19091`이 `UP`이면 Actuator에서 지표를 읽고 있는 상태다.
2. [Grafana 대시보드](http://127.0.0.1:13000/d/donworry-local-payment)를 열고 실행 문서의 서명 결제 명령을 한 번 실행한다. 터미널에서 POST의 응답 코드와 마지막 조회의 `CAPTURED`를 확인한다.
3. Grafana가 데이터를 새로 읽으면 상단 **HTTP 접수와 자동 매입 건수**에서 매입 건수가 올라간다. POST가 `202`였다면 HTTP 접수 건수도 올라간다. 바로 옆 지연 패널에서 두 시간이 어떻게 찍히는지 본다.
