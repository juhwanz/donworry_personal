# 결제 중복·FDS·재시작 1차 측정

[#22](https://github.com/juhwanz/donworry_personal/issues/22) · [실행 절차와 대조 SQL](README.md#결제-중복fds서버-재시작)

## 실행 조건

- 백엔드 `f0b36e84`의 JAR, macOS arm64, Temurin 21.0.13.1, MariaDB 11.8.9, k6 2.4.0. 별도 Compose 프로젝트의 새 시험 DB에 Flyway 마이그레이션 91개를 적용했다. 앱과 웹훅 수신기는 루프백에 바인딩했다.
- FDS는 Flyway 기본 규칙을 사용했다. 직원 판정은 합성 보안 직원 계정으로 했다. `AI_SERVER_ENABLED=false`로 고정 문장 보고서를 생성했다. FDS 오류 전용 실행에서만 `fds.demo-error.enabled=true`를 지정했다.
- `DONWORRY_SCHEDULING_ENABLED=true`로 웹훅 발송, 가맹점 nonce 정리, 가입 신청 및 요청 횟수 정리, 로그인·접근 거절 기록 정리, 접근 탐지 조치 복구 및 기록 정리, 내부자 보고서의 실패 이벤트 재전송 작업이 활성화됐다. 정산 배치와 AI 시간 초과·ML 채점은 껐다. 환불 재전송은 기본 설정을 사용했다.

## 중복과 FDS

| 시나리오 | 요청과 응답 | DB와 웹훅 대조 |
| --- | --- | --- |
| 서명 결제, 같은 키와 본문 | 동시 12건 모두 `202`, 전부 결제 ID 1. 매입 후 재요청 `200`에서 같은 ID. 같은 키·다른 금액은 `409 IDEMPOTENCY_KEY_CONFLICT`. | 결제·매입·정산 예정 각 1건. 결제 1,000원, 정산 예정 960원. |
| 결제창, 같은 세션 | 동시 8건 가운데 `200` 1건, `503` 7건. 연달아 제출한 뒤 최종 결과는 `CAPTURED`. | 결제 ID 2. 결제·매입·정산 예정 각 1건. 결제 1,000원, 정산 예정 960원. 최종 웹훅 한 번, 서명 조회 한 번. |
| FDS 보류와 직원 승인 | 같은 고객의 세 번째 60만 원 결제가 `REVIEW` 60점, `HELD`. 시험 도구가 결제 요청 시작 후 0.225초에 사건 연결을 확인했다. | 결제 ID 5, 사건 1. `ACCEPT` 뒤 결제 `CAPTURED`, 인계 `CAPTURE/ACCEPTED`, 매입·정산 예정 각 1건. 정산 예정금 576,000원. |
| FDS 보류와 직원 취소 | 같은 조건에서 `HELD`. 시험 도구가 결제 요청 시작 후 0.224초에 사건 연결을 확인했다. | 결제 ID 8, 사건 2. `REJECT` 뒤 결제 `VOIDED`, 인계 `VOID/ACCEPTED` 한 건, 매입·정산 예정 0건. |
| FDS 거절 | 서명 결제 ID 10·18은 `DENY` 80점, 결제창 ID 19는 100점. 가맹점 서명 조회 결과는 `DENIED`와 `FDS_REJECTED`. | 거절 3건 모두 승인·매입·정산 예정 0건. 결제창 웹훅도 `DENIED`, `FDS_REJECTED`, `authorized=false`. |
| FDS 오류와 재평가 | 기본 설정의 오류 장치 호출은 직원 로그인 상태에서도 `403`. 시험 설정에서 오류를 두 번 준비했고, 최초 평가와 재평가에서 `ERROR`. 재평가 결과는 `MANUAL_REVIEW`. 같은 요청을 다시 보내니 `200`으로 기존 복구 ID와 완료 시각을 반환했다. | 결제 ID 151은 `PENDING`, 매입·정산 예정 0건. 최초 평가 1건, 재평가 1건. |

사건 연결 시간은 클라이언트에서 요청을 시작해 연결 조회가 성공할 때까지 잰 값이다. 각 경로에서 확인한 표본 수는 표의 건수와 같다.

## 부하 중 백엔드 강제 종료

`smoke`의 초당 10건 구간에서 강제 종료한 5회는 종료 직후 미완료 장부가 모두 0건이었다. 유효한 중단 표본을 확보하기 위해 목표를 초당 100건으로 조정했다. 20초로 설정한 `restart` 시나리오에서 백엔드 프로세스에 시작 약 9초 뒤 `SIGKILL`을 보냈다. 이후 k6를 중단했고 DB는 계속 가동했다. 같은 JAR을 띄우고 기동을 확인한 8초 뒤 다시 조회했다. 실행 ID는 `81f99bfb46bf415faf224f7d52dc2317`이다.

k6는 요청 시작 889건과 응답 기록 592건을 남겼다. 응답 기록은 `202` 571건, `503` 15건, 연결 오류로 HTTP 응답이 없었던 표본 6건이다. 전체 HTTP 지연 표본은 593건으로 p95 3.46초, p99 4.14초였다. 강제 종료 실험이라 이 수치는 정상 처리량의 기준으로 쓰지 않는다.

| 이벤트 | 강제 종료 직후 | 재기동 8초 뒤 |
| --- | ---: | ---: |
| `CaptureRequested` · `PUBLISHED` | 510 | 510 |
| `CaptureRequested` · `PROCESSING` | 4 | 4 |
| `CaptureCompleted` · `PUBLISHED` | 65 | 65 |
| 합계 | 579 | 579 |

같은 실행의 결제 674건 가운데 12건은 `CAPTURED`, 662건은 `PENDING`이었다. 미완료 이벤트 579행은 승인된 결제 577건에 속한다. 나머지 85건은 승인 참조와 미완료 장부 기록이 없는 `PENDING`이었다. 요청 단계는 `RECEIVED` 71건, `EVALUATED` 14건이었다. 이 85건도 재측정에서 함께 세어야 결제 재시작 결과와 장부 재전송 결과를 각각 판단할 수 있다. 전체에서 중복 주문 참조는 0건이었다. 매입·정산 예정이 함께 존재한 77건 모두 매입액 1,000원, 수수료 각 20원, 정산 예정금 960원이었다.

## 이벤트별 처리 지점에서 강제 종료

부하 표본과 별도로 Java 디버거로 처리 지점을 지정했다. 각 실행에서 새로 멈춘 행만 집계하며, 이전 실행에서 남은 행은 뺐다.

| 중단 지점 | 종료 직후 | 재기동 뒤 |
| --- | --- | --- |
| 매입 요청 리스너 진입 | 결제 143, `CaptureRequested / PROCESSING` 1건 | 동일 1건, 결제 `PENDING`, 매입·정산 예정 0건 |
| 매입 완료 리스너 진입 | 결제 150, `CaptureCompleted / PROCESSING` 1건 | 동일 1건, 결제 `PENDING`, 매입·정산 예정 각 1건 |
| `PaymentHeld` 리스너 진입 | 결제 146, `PROCESSING` 1건 | 동일 1건, 결제 `HELD`, 사건·보고서 0건 |
| 사건 생성 뒤 보고서 요청 전 | 결제 149, 사건 5, `PaymentHeld`와 보고서 요청 `CaseEvidenceChanged`가 각각 `PROCESSING` | 동일 2건, 사건 1건, 보고서 0건 |
| 보고서 행 저장 뒤 본문 생성 전 | 결제 830, 사건 6, 보고서 5가 v1 `PENDING`. 이벤트 2건 `PROCESSING` | 같은 보고서 ID·버전에서 `SUCCEEDED` 1건. 장부 2행은 `PROCESSING`에 머묾 |
| 직원 승인 판정 뒤 매입 호출 전 | 결제 13, 승인 판정 1건, `CAPTURE/REQUESTED`, `HandoffRequested / PROCESSING` 1건 | 동일 1건, 결제 `HELD`, 인계 `REQUESTED`, 매입·정산 예정 0건 |
| 직원 취소 판정 뒤 승인 취소 호출 전 | 결제 16, 취소 판정 1건, `VOID/REQUESTED`, `HandoffRequested / PROCESSING` 1건 | 동일 1건, 결제 `HELD`, 인계 `REQUESTED`, 매입·정산 예정 0건 |

웹훅 결제 142의 첫 전송은 수신기가 `503`을 반환했다. 재시도 예약이 저장된 직후 백엔드를 강제 종료했다. 재기동 후 수신기에 같은 `evt_142_CAPTURED_A`가 두 번째로 도착했고, 서명 조회 결과 `CAPTURED`·1,000원으로 주문을 한 번 반영했다. DB의 재시도 예약과 실패 횟수는 해소됐다.

결제 831에서는 수신기가 반환한 `503`을 앱이 받은 뒤, 발송 결과를 DB에 기록하기 전에 강제 종료했다. 재기동 뒤 같은 이벤트 `evt_831_CAPTURED_A`가 두 번째로 도착했고 서명 조회가 `CAPTURED`·1,000원을 반환했다. 세션에 `notified_status=CAPTURED`가 기록됐고 발송 예약이 해소됐다.

## 검사와 미검증

- `./gradlew bootJar`로 `f0b36e84` 백엔드를 패키징했다. `./gradlew -PmariaDbShard=payment-fds mariaDbTest --tests '*PaymentFdsReevaluationMariaDbTests' --tests '*PaymentWebhookMariaDbTests' --tests '*PaymentHttpMariaDbTests'`에서 46개가 통과했다.
- Python 검증 도구를 실행하고 `py_compile`로 구문을 검사했다. k6의 `baseline`, `smoke`, `restart` 실행 옵션을 검사했고, `smoke`와 `restart` 모드를 실제로 실행했다. `git diff --check`를 통과했다.
- 이미 저장된 `PENDING` 고정 문장 보고서는 복구를 확인했다. 실제 AI 서버에 접수된 `RUNNING` 보고서와 장시간 부하, 전체 백엔드 검사, #23·#24 반영 뒤 재측정은 이번에 실행하지 않았다.

## 1차 측정 이후 예외 경로 추가 검증

같은 백엔드 `f0b36e84`와 새 시험 DB로 실행했다. 이전 도구가 동시 제출의 일부 HTTP 오류와 결제창 재제출 오류를 실패로 처리하지 않는 문제를 회귀 검사로 재현했다. 변경 후에는 각 요청의 응답을 확인하고, 예상 밖 HTTP 응답과 연결 오류에서 실행이 실패한다.

- 기본 HikariCP 풀 한도 10에서 동일 키 서명 결제 12건 중 `500 PAYMENT_INTERNAL_ERROR` 11건과 `503 PAYMENT_PROCESSING_UNAVAILABLE` 1건을 받았다. 풀의 연결 10개가 모두 사용 중인 상태에서 연결 획득이 30초 만에 실패한 로그를 확인했다. 검증 도구는 HTTP 500으로 실패했다. 이 주문은 DB에 `PENDING` 한 건으로 남았다.
- 같은 실행 로그에서 `uk_payment_orders_merchant_order`에 대한 동시 INSERT 충돌 직후 연결 획득 대기가 나타났다. `PaymentRequestAdmissionService`는 해당 제약 충돌을 새 트랜잭션으로 재시도한다. `PaymentHttpExceptionHandler`는 `DataAccessException`을 503으로 처리하고 그 외 예상 밖 예외는 500으로 처리한다. 보존 로그에는 요청별 예외 스택과 연결 점유 위치가 없어 11건이 500으로 분류된 경로와 연결을 오래 쥔 트랜잭션은 추가 확인이 필요하다.
- 같은 시나리오를 시험 앱의 풀 한도 24로 실행했을 때는 서명 결제 12건이 모두 `202`, 결제창 8건은 `200` 1건과 `503 PAYMENT_PROCESSING_UNAVAILABLE` 7건이었다. 두 경로 모두 결제·매입·정산 예정이 한 건씩이었다. 결제창의 재제출 두 차례가 통과했고 수신기에 최종 웹훅이 한 번 도착했다.
- 최초 평가만 `ERROR`인 결제 5는 재평가에서 `ALLOW`와 `COMPLETED`를 반환했고 최종 `CAPTURED`에 도달했다. DB에는 최초 `ERROR`와 재평가 `ALLOW`가 각 1건, 매입과 정산 예정도 각 1건이었다. 재평가도 `ERROR`를 낸 결제 4는 `MANUAL_REVIEW`와 `PENDING`에 머물렀다.
- 기본 풀 한도에서 `RECEIVED`(결제 6)와 `EVALUATED`(결제 7)에 각각 중단점을 걸고 강제 종료했다. 재시작 후 두 결제 모두 승인 참조와 이벤트 기록 없이 `PENDING`이었다. 최초 본문과 멱등 키로 다시 제출하자 같은 결제 ID가 `CAPTURED`에 도달했다. 각 결제의 평가·매입·정산 예정은 한 건씩이었다. 확인 범위는 단계별 대표 주문 한 건의 재요청이다.
- `python3 -m unittest discover -s ops/load-test -p 'test_payment_failure_check.py'` 6개 및 Python 구문 검사, `git diff --check`가 통과했다.

## #24 반영 후 부하 중 강제 종료 재측정 (2026-12-16)

[#24 공통 재전송](https://github.com/juhwanz/donworry_personal/issues/24) · [ADR-0090](../../docs/decisions/0090-event-publication-redelivery.md)

백엔드 `78faa44d`의 코드로 빌드한 JAR의 SHA-256은 `a9d448f1e7eeff86ebe70b79d6e8f03f18283ca3765a42664a074d27a862654b`다. macOS arm64, Temurin 21.0.13.1, MariaDB 11.8.9, k6 2.4.0, 전용 새 시험 DB와 기본 FDS 시드, 예약 작업 켜짐, AI 서버 꺼짐 조건이다. 초당 100건·20초 시나리오의 시작 9초 뒤 JAR 프로세스에 `SIGKILL`을 보냈다. DB는 유지하고 같은 JAR로 재기동했다. 실행 ID는 `98e3cfdad92869bcfc634ea33c10cee4`다.

| 이벤트 · 강제 종료 시 상태 | 변경 전 종료 직후 | 변경 전 재기동 8초 뒤 | 변경 후 종료 직후 | 변경 후 재기동 8초 뒤 |
| --- | ---: | ---: | ---: | ---: |
| `CaptureRequested` · `PUBLISHED` | 510 | 510 | 572 | 0 |
| `CaptureRequested` · `PROCESSING` | 4 | 4 | 6 | 0 |
| `CaptureCompleted` · `PUBLISHED` | 65 | 65 | 82 | 0 |
| `CaptureCompleted` · `PROCESSING` | 0 | 0 | 1 | 0 |
| 합계 | 579 | 579 | 661 | **0** |

- 기동 복구에서 661건을 다시 요청했고 661건이 완료됐다. 이전 프로세스의 미완료 건을 분류한 시점부터 마지막 완료 집계까지 약 5.1초였고, 마지막 집계 뒤 HTTP 포트가 열렸다. 재기동 8초·13초 시점의 SQL 조회에서 해당 실행의 미완료 기록은 모두 0건이었다.
- 결제 754건 중 `CAPTURED`는 종료 직후 41건에서 재기동 뒤 700건이 됐다. 주문 참조·매입·정산 중복 각각 0건, 매입과 정산이 누락된 `CAPTURED` 결제 0건, 금액 불일치 0건이었다.
- 미승인 `PENDING` 54건(`RECEIVED` 39건, `EVALUATED` 15건)은 장부에 재전송할 이벤트가 없었고 재기동 뒤에도 대기했다. 결제 요청 재개는 #22에서 별도로 추적한다.
- k6 요청 시작 884건, HTTP `202` 689건, `503` 4건을 기록했다. 강제 종료 시점 이후 응답 기록이 남지 않은 요청도 있어 이 수치는 정상 처리량으로 해석하지 않는다.

### 처리 지점별 강제 종료 재측정

같은 JAR로 각 지점을 `jdb`에서 중단한 뒤 프로세스만 강제 종료했다. 재기동 후 미완료 이벤트와 업무 테이블을 대조했다.

| 중단 지점 | 종료 직후 미완료 | 재기동 뒤 미완료 | 확인한 업무 결과 |
| --- | ---: | ---: | --- |
| 매입 요청 리스너 진입 | 1 | 0 | 결제 `CAPTURED`, 매입·정산 예정 각 1건 |
| 매입 완료 리스너 진입 | 1 | 0 | 결제 `CAPTURED`, 기존 매입·정산 예정 각 1건 |
| 보류 이벤트 리스너 진입 | 1 | 0 | 사건 1건, 보고서 v1 `SUCCEEDED` |
| 사건 생성 뒤 보고서 요청 전 | 2 | 0 | 기존 사건 1건, 보고서 v1 `SUCCEEDED` |
| 보고서 행 저장 뒤 본문 생성 전 | 2 | 0 | 같은 보고서 ID·v1에서 `PENDING` → `SUCCEEDED` |
| 직원 승인 판정 뒤 매입 호출 전 | 1 | 0 | 판정·인계 각 1건, `CAPTURE/ACCEPTED`, 결제 `CAPTURED`, 매입·정산 예정 각 1건 |
| 직원 취소 판정 뒤 승인 취소 호출 전 | 1 | 0 | 판정·인계 각 1건, `VOID/ACCEPTED`, 결제 `VOIDED`, 매입·정산 예정 0건 |

보고서 행 저장 뒤의 중단 표본에서는 보류 결제와 보고서 이벤트가 같은 사건을 갱신하면서 첫 재전송 중 MariaDB 교착이 한 번 발생했다. 같은 기동의 두 번째 순회가 해당 실패 발행 1건을 다시 전달해 장부 미완료가 0건으로 줄었다.

### 재전송 중 다시 강제 종료

매입 요청 리스너 진입에서 첫 프로세스를 종료하니 `CaptureRequested`가 `PROCESSING`·시도 1회였다. 두 번째 프로세스는 같은 발행을 `RESUBMITTED`로 바꾼 직후, 리스너를 부르기 전에 강제 종료했다. 장부에 `RESUBMITTED`·시도 2회가 남았다. 세 번째 프로세스에서 그 발행은 시도 3회로 `COMPLETED`가 됐고, 후속 `CaptureCompleted`도 완료됐다. 결제는 `CAPTURED`였고 매입·정산 예정은 각 1건이었다.

## #29 최종 코드 재측정 (2026-12-17)

[PR #29](https://github.com/juhwanz/donworry_personal/pull/29)의 최종 커밋 `6937e541`에서 빌드한 JAR로 초당 100건·20초 부하를 보내고 시작 9초 뒤 백엔드를 강제 종료했다. 이 커밋의 파일 트리는 `dev` 병합 커밋 `37f4eee7`과 같다. 실행 ID는 `0d0b686c0ff658cdca377a47b245128a`이고, JAR의 SHA-256은 `f302cfb4a1d0e9b86886d46b4617e6ef9969e0923c41b806260528d97ff248bf`다.

| 이벤트 · 강제 종료 시 상태 | 변경 전 종료 직후 | 변경 전 재기동 8초 뒤 | 최종 코드 종료 직후 | 최종 코드 재기동 8초 뒤 |
| --- | ---: | ---: | ---: | ---: |
| `CaptureRequested` · `PUBLISHED` | 510 | 510 | 424 | 0 |
| `CaptureRequested` · `PROCESSING` | 4 | 4 | 5 | 0 |
| `CaptureCompleted` · `PUBLISHED` | 65 | 65 | 52 | 0 |
| 합계 | 579 | 579 | 481 | **0** |

- 장부에서 이전 프로세스의 미완료 481건을 분류한 뒤 약 6.2초 만에 마지막 재전송 완료가 기록됐다. HTTP 기동 8초·13초 뒤 미완료 이벤트는 모두 0건이었다.
- 결제 569건 중 `CAPTURED`는 종료 직후 16건에서 재기동 뒤 496건이 됐다. 주문 참조·매입·정산 중복, `CAPTURED` 결제의 매입·정산 누락, 금액 불일치는 각각 0건이었다.
- 승인 참조와 재전송할 이벤트가 없는 미승인 `PENDING` 73건은 8초·13초 조회에서 그대로였다. `RECEIVED` 57건과 `EVALUATED` 16건의 자동 재개는 [#30](https://github.com/juhwanz/donworry_personal/issues/30)에서 추적한다.

### 최종 JAR 추가 강제 종료 시험

같은 JAR과 부하 조건으로 새 시험 DB에서 9초 시점에 다시 강제 종료했다. 실행 ID는 `f885f6ec31abdbecf7364244aecfc7d9`다. k6가 시작한 요청 884건 중 HTTP `202` 608건, `503` 26건, HTTP 응답 없이 종료된 표본 2건을 기록했다. 나머지 요청은 응답 기록 전에 실행이 종료됐다.

| 이벤트 · 강제 종료 시 상태 | 종료 직후 | 재기동 8초 뒤 | 재기동 13초 뒤 |
| --- | ---: | ---: | ---: |
| `CaptureRequested` · `PUBLISHED` | 524 | 0 | 0 |
| `CaptureRequested` · `PROCESSING` | 5 | 0 | 0 |
| `CaptureCompleted` · `PUBLISHED` | 67 | 0 | 0 |
| `CaptureCompleted` · `PROCESSING` | 2 | 0 | 0 |
| 합계 | 598 | **0** | **0** |

598건은 분류를 마친 시점부터 약 4.4초 뒤에 모두 완료됐다. 결제 705건 중 `CAPTURED`는 27건에서 622건이 됐다. 주문 참조·매입·정산 중복, `CAPTURED` 결제의 매입·정산 누락, 금액 불일치는 각각 0건이었다. 승인 참조가 없는 `PENDING` 83건(`RECEIVED` 66건, `EVALUATED` 17건)은 재기동 뒤에도 대기했다.

같은 JAR을 `jdb`로 중단하는 7개 시험에서도 강제 종료 직후 생긴 미완료 장부 행이 재기동 뒤 모두 해소됐다. 고정 문장 보고서는 사건마다 v1 한 건이 `SUCCEEDED`였다.

| 중단 지점 | 종료 직후 미완료 | 재기동 뒤 미완료 | 확인한 업무 결과 |
| --- | ---: | ---: | --- |
| 매입 요청 | 1 | 0 | `CAPTURED`, 매입·정산 예정 각 1건 |
| 매입 완료 | 1 | 0 | `CAPTURED`, 기존 매입·정산 예정 각 1건 |
| 보류 사건 생성 전 | 1 | 0 | 사건 1건, 보고서 v1 `SUCCEEDED` |
| 사건 생성 뒤 보고서 요청 전 | 2 | 0 | 기존 사건 1건, 보고서 v1 `SUCCEEDED` |
| 보고서 행 저장 뒤 본문 생성 전 | 2 | 0 | 같은 보고서 ID·v1에서 `PENDING` → `SUCCEEDED` |
| 직원 승인 판정 뒤 매입 호출 전 | 1 | 0 | 판정·인계 각 1건, `CAPTURE/ACCEPTED`, `CAPTURED`, 매입·정산 예정 각 1건 |
| 직원 취소 판정 뒤 승인 취소 호출 전 | 1 | 0 | 판정·인계 각 1건, `VOID/ACCEPTED`, `VOIDED`, 매입·정산 예정 0건 |

### 기본 DB 풀에서 동일 키 요청 재시험

같은 `6937e541` JAR과 1차 `f0b36e84`에 사용한 보존 JAR로 각각 확인했다. 각 JAR에서 격리된 새 MariaDB 11.8.9와 기본 HikariCP 풀 한도 10으로 서명 결제 12건을 동시에 제출했다. 묶음마다 새 주문과 멱등 키를 사용했다. 두 JAR에서 모두 첫 묶음은 12건 모두 `202`였고, 둘째와 셋째는 각각 `202` 1건과 `503 PAYMENT_PROCESSING_UNAVAILABLE` 11건이었다. 각 실행에서 세 주문 모두 `CAPTURED`에 도달했고 결제·매입·정산 예정은 주문마다 한 건씩이었다.

각 JAR의 예외 처리 로그에 `fds_evaluations` INSERT 교착으로 인한 `CannotAcquireLockException` 21건과, 같은 고객의 평가 이력에 대한 `SELECT … FOR UPDATE`에서 조회 후 레코드가 변경돼 발생한 `JpaSystemException` 1건이 기록됐다. 두 예외 모두 `DataAccessException` 처리 경로에서 503을 반환했다. 이 실행에서 연결 획득 시간 초과와 HTTP 500은 관찰되지 않았다. FDS 평가 경합과 1차 연결 고갈의 원인·수정 범위는 [#31](https://github.com/juhwanz/donworry_personal/issues/31)에서 추적한다.

## #30 미승인 요청 재기동 검증 (2026-12-17)

`29255223` 기반 #30 변경에서 빌드한 JAR의 SHA-256은 `17ca4aa49daf98c7e75936d4774a57c844e4dfcf75fce856ddde5804737a182c`다. 실행 ID는 `i30-b6232ca566`이다. 새 시험 MariaDB에서 단계별로 한 건을 제출하고, `jdb` 중단점에서 백엔드를 `SIGKILL`로 종료했다. 동일 DB에서 예약 작업을 켜고 서버를 다시 띄웠다. 그 뒤 가맹점은 서명 GET으로 상태만 확인했다.

| 종료 시점 | 결제 ID | 재기동 후 상태 | 자동 복구 | 최초 평가 | 승인 | 매입 | 정산 예정 |
| --- | ---: | --- | ---: | ---: | ---: | ---: | ---: |
| 접수 커밋 직후 `RECEIVED` | 1 | `CAPTURED` | 1회 | 1건 | 1건 | 1건 | 1건 |
| 평가 커밋 직후 `EVALUATED` | 2 | `CAPTURED` | 1회 | 1건 | 1건 | 1건 | 1건 |

두 건의 결제 ID와 최초 평가 UUID가 재기동 전후 일치했다. `EVALUATED`의 저장된 평가 ID도 유지됐다. 이 실행은 지정된 두 중단점의 단일 결제를 검증했다.
