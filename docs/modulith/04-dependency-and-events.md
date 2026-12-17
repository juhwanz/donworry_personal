# 04. 의존 방향과 이벤트

[← Modulith 문서 목차](README.md)

결정 기록 원문: [ADR-0012](../decisions/0012-payment-settlement-dependency.md)

## 1. 의존 방향

화살표는 **"import해도 된다(호출해도 된다)"** 는 허락입니다. 화살표 반대 방향의 import는 금지입니다.

```mermaid
flowchart TB
    identity["identity (P1)"]
    fds["fds (P2)"]
    settlement["settlement (P6)"]
    payment["payment (P5)"]
    investigation["investigation (P3·P4)"]

    fds --> identity
    payment --> fds
    settlement --> identity
    payment --> identity
    payment --> settlement
    investigation --> payment
    investigation --> fds
    investigation --> identity
```

| 모듈 | import해도 되는 모듈 |
| --- | --- |
| `identity` | 없음 |
| `fds` | identity |
| `settlement` | identity ([ADR-0038](../decisions/0038-settlement-identity-dependency.md) — 인증된 가맹점 확인) |
| `payment` | fds, identity, settlement |
| `investigation` | payment, fds, identity |

### 왜 `payment → settlement`인가

ADR-0012는 당시 정산 후 취소 금지 전제를 확인하기 위해 `payment → settlement`로 정했습니다. 해당 제한 전제는 [ADR-0054](../decisions/0054-full-cancellation-policy.md)로 대체됐으며 현재 정책은 정산 완료 후에도 전액 취소·환불을 허용합니다. 의존 방향은 유지하며 P5가 P6 공개 매입 조회·이벤트 타입을 사용합니다.
정산 후 취소의 차감 반영과 상세 전달 계약은 #153·#233 후속입니다. 정책 결정과 구현·검증을 구분합니다. Notion의 이전 설명과 남은 계약 차이는 [문서 대조 현황](../README.md)을 봅니다.

## 2. 동기 호출과 이벤트 — 언제 무엇을 쓰나

| | 동기 호출 (`api/` 인터페이스) | 이벤트 |
| --- | --- | --- |
| 방향 | 화살표 방향으로만 | **양방향 가능** (클래스 위치만 지키면) |
| 결과 | 바로 받음 | 받지 않음 (보내고 끝) |
| 트랜잭션 | 호출한 쪽과 같은 흐름 | 보낸 쪽 **커밋 후** 받는 쪽이 따로 처리 |
| 쓰는 때 | 결과가 있어야 다음 단계로 갈 수 있을 때 | "이런 일이 있었다"를 알리기만 할 때, 화살표 반대로 알려야 할 때 |
| 우리 예 | payment → fds 위험 평가, investigation → payment 금융 조치 요청 | `PaymentHeld`, `CaptureRequested`, 매입 결과, 인계 결과 |

**규칙:** 화살표 반대 방향으로 알릴 일은 반드시 이벤트로 보냅니다. 예) settlement가 payment에 "매입 접수됐다"를 알리는 것.

## 3. 이벤트는 양방향, 코드 의존은 한 방향

이벤트를 **보내는 쪽과 받는 쪽 모두 그 이벤트 클래스를 import**해야 합니다. 그러니 클래스가 어느 모듈에 있느냐가 의존 방향을 결정합니다.

> **이벤트 클래스는 두 모듈 중 상대가 import해도 되는 쪽(의존 화살표를 받는 쪽)의 `api/`에 둔다.**

### 예: `CaptureRequested` — payment가 보내고 settlement가 받음

```java
// ❌ payment.api에 두면
package com.donworry.payment.api;
public record CaptureRequested(...) {}

// settlement가 받으려면
import com.donworry.payment.api.CaptureRequested;   // settlement → payment 생김
// payment → settlement 와 합쳐져 순환 → ModularityTests 실패
```

```java
// ✅ settlement.api에 두면
package com.donworry.settlement.api;
public record CaptureRequested(...) {}

// payment (보내는 쪽)
import com.donworry.settlement.api.CaptureRequested;   // payment → settlement ✅ 허용된 방향
events.publishEvent(new CaptureRequested(...));

// settlement (받는 쪽)
@ApplicationModuleListener
void on(CaptureRequested event) { ... }                // 자기 모듈 클래스 — import 없음
```

### 우리 이벤트 위치

| 이벤트 | 보내는 쪽 → 받는 쪽 | 클래스 위치 |
| --- | --- | --- |
| `PaymentHeld` (HELD 발생) | payment → investigation | `payment.api` |
| `PaymentActionResult` (금융 조치 완료 결과, [ADR-0027](../decisions/0027-payment-actions.md)) | payment → investigation | `payment.api` |
| `CaptureRequested` (매입 요청) | payment → settlement | `settlement.api` |
| 매입 접수 결과 (예: `CaptureIntakeAccepted` · `CaptureIntakeRejected`) | settlement → payment | `settlement.api` |
| 매입 실행 결과 (예: `CaptureCompleted` · `CaptureFailed`) | settlement → payment | `settlement.api` |

위 표는 ADR-0012의 기존 접수·실행 분리안입니다. #104의 [완료 통지 기반 접수 확인 제안](../decisions/0018-payment-mvp-capture-completion.md)은 P3·P6 합의 전이며 의존 방향·타입 위치는 유지합니다.

이름 · 필드는 아직 합의 중입니다 ([ADR-0012 합의가 필요한 것](../decisions/0012-payment-settlement-dependency.md#합의가-필요한-것)).

### 받는 쪽이 꼭 할 일 — 멱등

이벤트는 재발행될 수 있어서 **같은 이벤트가 두 번 올 수 있습니다.** 받는 쪽은 이미 처리한 이벤트인지 확인하고 한 번만 반영합니다.

```text
CaptureRequested(paymentId=101) 도착 → captures에 저장
CaptureRequested(paymentId=101) 또 도착 → 이미 있음 → 저장하지 않고 넘어감
```

### 중복 수신 검증 (개인 저장소 #23)

| 수신 메서드 | 중복될 수 있는 결과 | 한 번만 반영하는 근거 |
| --- | --- | --- |
| `CaptureRequestedListener.on` | 매입, 정산 예정금, 매입 완료 통지 | `paymentId` 유일 제약과 매입·정산의 단일 트랜잭션으로 막는다. 유일 제약 충돌 시 먼저 커밋된 매입을 읽는다 |
| `CaptureCompletedListener.on` | 결제 상태 전이, 직원 조치 완료 통지 | 결제 행을 잠근 뒤 결제·조치 상태를 확인한다. 완료된 조치는 저장된 결과와 대조한다 |
| `PaymentRefundSucceededListener.on` | 환불 조정, 정산 제외 또는 차감 | 가맹점 정산 경계에서 직렬화하고 `cancellationId`로 저장된 조정을 확인한다 |
| `PaymentHeldListener.on` | 사건과 결제 연결, 증거 버전 증가 | 결제 ID로 기존 연결을 확인하며 DB 유일 제약이 동시 연결을 막는다 |
| `InvestigationAfterCommitListener.on(CaseEvidenceChanged)` | 보고서 생성과 AI 요청, 사건 상태 이력 | 현재 증거 버전의 보고서가 있으면 새 요청을 만들지 않는다. 상태 재계산은 전이가 있을 때만 이력을 남긴다 |
| `InvestigationAfterCommitListener.reflectCustomerVoid` | 고객 취소·사건 종료 이력 | 사건 행을 잠근 뒤 반영된 결제를 건너뛴다 |
| `InvestigationAfterCommitListener.on(HandoffRequested)` | 직원 금융 조치 요청, 매입 또는 취소, 인계 이력 | 완료된 인계는 요청을 건너뛴다. 대기 중인 인계의 요청이 겹치면 P5에 같은 멱등키를 보내고, P5는 저장된 조치를 재사용한다 |
| `PaymentActionResultListener.on` | 인계 완료·실패와 사건 상태 이력 | 멱등키로 인계 행을 잠그고 기존 결과와 대조한다. 실제 완료 시각 보완도 이력에서 한 번만 기록한다 |
| `PaymentCustomerVoidListener.on` | 고객 취소·사건 종료 이력 | 사건 행을 잠그고 P5 원본 및 이미 반영된 `cancellationId`를 확인한다 |
| `FdsEvaluationFailureAnalyzedListener.on` | 분석 결과 재저장, 재평가 진행 상태 초기화 | 복구 행을 잠그고 같은 분석 결과면 진행 상태와 최초 요청 정보를 보존한다 |
| `StaffAccessRecordedListener.on` | 경보·근거 추가, 이미 처리한 경보 갱신 | 직원별로 직렬화한 뒤 이벤트 ID를 확인한다. 첫 수신의 탐지와 처리 기록을 같은 트랜잭션으로 커밋한다 ([ADR-0089](../decisions/0089-staff-access-event-receipts.md)) |
| `StaffLoginUnderAttackListener.on` | 경보 갱신, 정지 기록·세션 만료 중복 | 경보에 남은 첫·마지막 로그인 시각과 마지막 판정 시각을 확인한다. 열린 경보의 예전 알림은 최신 요약을 보존한다. 계정 정지는 P1이 별도 트랜잭션에서 계정 잠금을 잡고 기존 정지를 확인한다 |
| `OperatorAccessDeniedListener.on` | 거절 건수·탐지 근거 증가, 계정 정지 | 계정별로 수신을 직렬화하고 P1의 이벤트 ID로 기존 거절을 확인한다 |
| `InsiderAlertRaisedListener.on` | 내부자 사건·경보 연결 또는 보고서 요청 | 경보 ID로 기존 연결을 찾는다. 같은 등급을 다시 받으면 사건을 갱신하지 않는다 |
| `InsiderReportListener.on` | 내부자 해제 검토 보고서 버전 증가 | 사건별 잠금과 보고서 생성 계기 조회로 이미 기록된 판을 보존한다 |

순차 중복 수신을 검증하는 JUnit 메서드에 `@DuplicateDeliveryTest`로 리스너 클래스와 이벤트 타입을 적습니다. 메서드 이름이 `on`이 아니면 `method`도 적습니다. `./gradlew check`의 `EventListenerCoverageTests`가 운영 코드의 트랜잭션 이벤트 수신 메서드를 찾아 등록과 대조합니다. 테스트 본문에서는 첫 처리를 마친 뒤 같은 이벤트를 다시 전달하고 업무 결과의 건수 또는 상태를 확인합니다. 금융 데이터는 `mariaDbTest`로 확인하며, 매입 요청·매입 완료·환불·직원 금융 조치 인계는 두 처리가 겹치는 경우도 검증합니다.

## 4. 리스너 — `@ApplicationModuleListener`

받는 쪽은 Modulith가 제공하는 `@ApplicationModuleListener`를 붙입니다. 이 어노테이션 하나가 아래 세 가지를 합친 것입니다.

| 포함된 것 | 뜻 |
| --- | --- |
| `@TransactionalEventListener` | 보낸 쪽 트랜잭션이 **커밋된 뒤에만** 실행 (롤백되면 이벤트도 없던 일) |
| `@Transactional(propagation = REQUIRES_NEW)` | 받는 쪽은 **새 트랜잭션**에서 처리. 받는 쪽이 실패해도 보낸 쪽 저장은 유지 |
| `@Async` | 별도 스레드에서 실행 |

```text
P5: payment HELD 저장 + PaymentHeld 발행 ─ 커밋 ─┐
                                                 └▶ P3: (새 트랜잭션) Case 생성 ─ 커밋
P3가 실패해도 P5의 HELD는 그대로. P3 처리는 아래 발행 기록으로 다시 시도할 수 있음
```

- `@Async`는 비동기 실행이 켜져 있어야 별도 스레드로 동작합니다. 우리 코드에는 `@EnableAsync`가 없으므로, 실제로 별도 스레드에서 도는지(Modulith 자동 설정 포함)는 첫 이벤트를 구현할 때 확인하고 이벤트 공통 설정 작업에서 정합니다

## 5. 이벤트 발행 기록 (`EVENT_PUBLICATION`)

`spring-modulith-starter-jdbc`가 이벤트를 **DB 테이블에 기록**합니다. 테이블은 Flyway가 만듭니다 ([Flyway 03 4절](../flyway/03-how-we-use.md#4-첫-migration--event_publication)).

```text
① P5 트랜잭션 안에서: payment 저장 + EVENT_PUBLICATION에 "PaymentHeld → P3 리스너" 행 저장
② 커밋
③ P3 리스너 실행
   성공 → 그 행에 완료 시각(COMPLETION_DATE) 기록
   실패 → 완료 시각이 비어 있는 채로 남음 = "아직 처리 안 된 이벤트"
④ 남은 행은 다시 보낼 수 있음 (재발행)
```

| 장점 | 설명 |
| --- | --- |
| 이벤트가 사라지지 않음 | 발행 기록이 업무 데이터와 **같은 트랜잭션**에 저장되므로, 커밋됐는데 이벤트만 사라지는 일이 없다 |
| 실패 추적 | 완료 시각이 빈 행을 조회하면 처리 안 된 이벤트를 알 수 있다 |

- 기동 시 이전 프로세스의 미완료 발행을 복구하고, 가동 중에는 실패한 발행을 주기적으로 재전송합니다. 재시도 상한과 FDS 수동 복구 예외는 [ADR-0090](../decisions/0090-event-publication-redelivery.md)을 따릅니다.
- HTTP 수신은 기동 복구를 최대 10초 기다립니다. 한도에 도달하면 이미 시작된 전달은 이어지고, 기동 작업은 그 결과와 재시도 상한 도달을 기록합니다.
- 읽을 수 없는 발행은 실패 기록을 보존하고 로그에 남깁니다. 예약 작업은 이 기록을 건너뛰고 다음 이벤트를 확인합니다.
- 재발행이 있으므로 받는 쪽 **멱등 처리**가 필수입니다 ([3절](#받는-쪽이-꼭-할-일--멱등))

다음: [05 검사](05-verification.md)
