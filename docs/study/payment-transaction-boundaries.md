# 결제 한 건으로 읽는 트랜잭션 경계

[공부 노트 목차](README.md) · 기준 커밋 `f0b36e84` (`dev`)

가맹점이 `POST /api/payments`를 보내면 접수, FDS 평가, 승인, 매입, 정산 예정금 생성, `CAPTURED` 반영까지 진행된다. 이 과정은 트랜잭션 하나로 묶여 있지 않고 **7개의 작은 트랜잭션**으로 나뉜다. 이 노트는 어디서 끊었는지, 왜 끊었는지, 끊긴 사이에서 서버가 죽으면 어떻게 되는지를 그림으로 따라간다. 예상 20분.

- [ ] 결제 한 건이 몇 개의 트랜잭션으로 나뉘는지, 각각 무엇을 커밋하는지 말할 수 있다.
- [ ] `REQUIRED` · `REQUIRES_NEW` · `MANDATORY` · `NOT_SUPPORTED`가 이 흐름의 어디에 왜 쓰였는지 설명할 수 있다.
- [ ] 트랜잭션 사이에서 서버가 죽었을 때 어떤 상태로 남고 어떻게 이어지는지 말할 수 있다.
- [ ] 같은 주문으로 요청 두 개가 동시에 들어올 때 잠금이 어떻게 막는지 설명할 수 있다.

## 0. 먼저 용어 네 개

| 용어 | 뜻 |
| --- | --- |
| 트랜잭션 (Tx) | 함께 성공하거나 함께 취소되는 DB 변경 묶음. 확정은 **커밋**, 취소는 **롤백** |
| 전파 정책 (propagation) | 이미 트랜잭션이 진행 중일 때, 새로 호출된 메서드가 거기에 참여할지 따로 시작할지 정하는 규칙 |
| 행 잠금 (`FOR UPDATE`) | 읽은 행을 내 트랜잭션이 끝날 때까지 다른 트랜잭션이 고치지 못하게 잡아 두는 것. 코드에서는 `findBy...ForUpdate` |
| 이벤트 발행 기록 | Spring Modulith가 "이 이벤트를 누가 받아야 한다"를 `EVENT_PUBLICATION` 표에 적어 둔 것. 업무 데이터와 **같은 트랜잭션**으로 커밋된다 |

이 흐름에 나오는 전파 정책은 네 가지다.

| 정책 | 한 줄 뜻 | 이 흐름에서 쓰는 곳 |
| --- | --- | --- |
| `REQUIRED` (기본값) | 진행 중인 것이 있으면 참여하고, 없으면 새로 시작 | FDS 평가, 정산 예정금 생성 |
| `REQUIRES_NEW` | 진행 중인 것을 잠시 멈추고 **따로** 시작해서 따로 커밋 | 접수, 평가 저장, 승인, 매입 |
| `MANDATORY` | 반드시 호출한 쪽 트랜잭션에 참여. 혼자 불리면 예외 | 승인 상태 변경, 매입 완료 반영 |
| `NOT_SUPPORTED` | 트랜잭션 **없이** 실행 (진행 중인 것은 잠시 멈춤) | 전체 흐름 지휘, 매입 재조회 감싸기 |

## 1. 한눈에 보기

색칠한 상자 하나가 트랜잭션 하나다. 상자 밖의 화살표는 트랜잭션 없이 이어지는 구간이다.

```mermaid
flowchart TD
    A([가맹점 POST /api/payments]) --> T1

    subgraph REQ["요청 스레드 · PaymentRequestFlowService (트랜잭션 없음)"]
        T1["Tx1 접수<br/>주문·결제(PENDING)·요청 저장"]
        T2["Tx2 평가 입력 읽기<br/>(읽기 전용)"]
        T3["Tx3 FDS 평가<br/>fds 모듈이 평가 저장"]
        T4["Tx4 평가 결과 저장<br/>요청 단계 EVALUATED"]
        T5["Tx5 승인<br/>카드 승인 + 상태 변경<br/>+ 매입 요청 이벤트 기록"]
        T1 --> T2 --> T3 --> T4 --> T5
    end

    T5 -. "커밋 후 · 다른 스레드" .-> T6
    T6["Tx6 매입 (settlement)<br/>매입 + 정산 예정금<br/>+ 매입 완료 이벤트 기록"]
    T6 -. "커밋 후 · 다른 스레드" .-> T7
    T7["Tx7 매입 완료 반영 (payment)<br/>결제 CAPTURED"]

    T5 --> R([HTTP 응답])

    classDef tx fill:#e8f0fe,stroke:#4a6fa5,color:#111
    classDef async fill:#e9f7ef,stroke:#3c8d5a,color:#111
    class T1,T2,T3,T4,T5 tx
    class T6,T7 async
```

- **파란 상자 (Tx1~Tx5)**: 가맹점 요청을 처리하는 스레드에서 차례로 실행된다. 각자 따로 커밋된다.
- **초록 상자 (Tx6, Tx7)**: Tx5가 커밋된 **뒤에** 다른 스레드에서 실행된다. 그래서 HTTP 응답과 순서가 정해져 있지 않다. 응답이 먼저 나가면 `202`, 매입 반영이 먼저 끝나면 `200`이 될 수 있다 ([모니터링 노트](local-payment-monitoring.md) 1절).

## 2. 단계별로 보기

### Tx1 접수 — 같은 결제가 두 번 생기지 않게

[`PaymentRequestTransactionService.admit`](../../backend/src/main/java/com/donworry/payment/service/PaymentRequestTransactionService.java) · `REQUIRES_NEW` · 격리 수준 `READ_COMMITTED`

1. 같은 가맹점, 같은 멱등 키 요청이 이미 있으면 처음 결과를 그대로 돌려준다 (재전송).
2. 주문 행을 `FOR UPDATE`로 잠근다. 주문이 없으면 새로 만든다.
3. 잠금을 기다리는 동안 앞 요청이 같은 키로 커밋했을 수 있으므로 **키를 한 번 더 조회한다**.
4. 같은 주문에 진행 중이거나 성공한 결제가 있으면 거절한다. 거절·실패(`DENIED` · `DECLINED`)만 다시 시도할 수 있다.
5. 결제(`PENDING`)와 요청(`RECEIVED`)을 저장하고 커밋한다.

같은 주문으로 요청 두 개가 동시에 오면 이렇게 된다.

```mermaid
sequenceDiagram
    participant A as 요청 A
    participant DB as 주문 행
    participant B as 요청 B (같은 주문)
    A->>DB: FOR UPDATE (잠금 획득)
    B->>DB: FOR UPDATE (대기)
    A->>DB: 결제·요청 저장, 커밋 (잠금 해제)
    DB-->>B: 잠금 획득
    B->>B: 키 다시 조회 → 같은 키면 A 결과 반환<br/>다른 키면 "이미 결제 있음"으로 거절
```

**왜 `READ_COMMITTED`인가?** MariaDB 기본값인 `REPEATABLE_READ`에서는 3번의 "다시 조회"가 트랜잭션 처음에 찍힌 스냅샷을 읽을 수 있다. 그러면 A가 방금 커밋한 요청이 B에게 안 보인다. `READ_COMMITTED`는 조회할 때마다 그 시점에 커밋된 값을 읽는다.

**처음 보는 주문이 동시에 들어오면?** 둘 다 "주문 없음"을 보고 동시에 INSERT하면 유니크 제약(오류 코드 1062)에 걸린다. 그 트랜잭션은 이미 롤백 대상이라 더 쓸 수 없다. 그래서 [`PaymentRequestAdmissionService`](../../backend/src/main/java/com/donworry/payment/service/PaymentRequestAdmissionService.java)가 **새 트랜잭션으로** 최대 3번까지 다시 시도한다. 두 번째 시도에서는 상대가 만든 주문을 잠그고 위 그림처럼 진행된다. `REQUIRES_NEW`가 필요한 이유 중 하나다.

### Tx2 평가 입력 읽기 · Tx3 FDS 평가 — 평가 중에는 잠금을 잡지 않는다

[`PaymentRequestProcessingService.evaluationInput`](../../backend/src/main/java/com/donworry/payment/service/PaymentRequestProcessingService.java) (`REQUIRES_NEW`, 읽기 전용) → [`FdsEvaluationTransactionService.evaluate`](../../backend/src/main/java/com/donworry/fds/service/FdsEvaluationTransactionService.java) (`REQUIRED`)

- 요청 단계가 `RECEIVED`일 때만 평가 입력을 만든다. 이미 평가했으면 건너뛴다.
- FDS는 외부 서버가 아니라 **같은 앱 안의 `fds` 모듈**이다. Java 메서드 호출이지만 결제 트랜잭션 밖에서 부른다.
- 부르는 쪽([`PaymentRequestFlowService.submit`](../../backend/src/main/java/com/donworry/payment/service/PaymentRequestFlowService.java))이 `NOT_SUPPORTED`라서 진행 중인 트랜잭션이 없다. 그래서 FDS의 `REQUIRED`는 **새 트랜잭션을 연다**. 평가 기록은 fds 모듈이 자기 트랜잭션으로 커밋한다.
- 평가 요청 ID(UUID)는 Tx1에서 정해 저장해 둔다. 같은 ID로 다시 부르면 FDS는 저장된 평가를 돌려준다. 그래서 재시도해도 평가가 두 번 생기지 않는다.
- 잠금 경합으로 실패하면 최대 3번까지 다시 부른다 (`evaluateWithRetry`).

**왜 끊었나?** 평가가 결제 행 잠금 안에 있으면, 평가하는 동안 같은 결제의 다른 작업이 모두 기다린다. 평가 결과는 저장된 평가 ID로 다시 받을 수 있으니 같은 트랜잭션에 묶을 필요가 없다.

### Tx4 평가 결과 저장 — 결과를 먼저 확정한다

[`PaymentRequestProcessingService.saveEvaluation`](../../backend/src/main/java/com/donworry/payment/service/PaymentRequestProcessingService.java) · `REQUIRES_NEW`

- 결제 행과 요청 행을 `FOR UPDATE`로 잠그고 평가 결과를 요청에 기록한다.
- 결과가 `ALLOW` · `REVIEW` · `DENY`면 요청 단계가 `EVALUATED`가 된다.
- 결과가 `ERROR`면 요청 단계가 `NEEDS_REVIEW`가 되고 복구 작업 행을 저장한다. 결제는 `PENDING`으로 남고 승인으로 넘어가지 않는다. 직원이 재평가할 때까지 멈춘다.
- FDS 오류 보고는 이 트랜잭션이 **커밋된 뒤에** 보낸다. 보고가 실패해도 저장된 `ERROR`는 되돌리지 않는다.

### Tx5 승인 — 상태 변경과 매입 요청을 한 묶음으로

[`PaymentRequestProcessingService.authorize`](../../backend/src/main/java/com/donworry/payment/service/PaymentRequestProcessingService.java) (`REQUIRES_NEW`) → [`PaymentAuthorizationService.authorizeInTransaction`](../../backend/src/main/java/com/donworry/payment/service/PaymentAuthorizationService.java) (`MANDATORY`)

- 결제 행을 잠근 뒤 **지금 상태가 아직 승인 전 `PENDING`인지 다시 확인한다** (`requireUnapprovedPending`). 평가 당시의 상태가 아니라 잠금으로 확인한 현재 상태에 규칙을 적용한다.
- 판정별 결과 ([`PaymentRules`](../../backend/src/main/java/com/donworry/payment/service/PaymentRules.java)):

  | FDS 판정 | 카드 승인 | 결제 상태 | 같은 트랜잭션에서 발행하는 이벤트 |
  | --- | --- | --- | --- |
  | `ALLOW` | 성공 | `PENDING` (승인됨) | `CaptureRequested` → 매입으로 |
  | `REVIEW` | 성공 | `HELD` | `PaymentHeld` → 조사 모듈이 Case 생성 |
  | `ALLOW` · `REVIEW` | 거절 | `DECLINED` | 없음 |
  | `DENY` | 요청 안 함 | `DENIED` | 없음 |

- 이벤트는 `publishEvent`로 발행하지만 받는 쪽은 바로 실행되지 않는다. 이 트랜잭션 안에서는 **"받을 쪽이 있다"는 발행 기록만** `EVENT_PUBLICATION`에 적히고, 결제 상태와 함께 커밋된다.

**왜 `MANDATORY`인가?** 승인 로직이 혼자 불려서 따로 커밋되면 "상태는 승인됐는데 요청 단계는 그대로", "승인은 됐는데 매입 요청 기록이 없음" 같은 반쪽 상태가 생길 수 있다. `MANDATORY`는 호출한 쪽 트랜잭션이 없으면 예외를 던져서 반드시 한 묶음으로 커밋되게 강제한다.

### Tx6 매입 — 매입과 정산 예정금은 함께

[`CaptureRequestedListener`](../../backend/src/main/java/com/donworry/settlement/listener/CaptureRequestedListener.java) → [`CaptureService`](../../backend/src/main/java/com/donworry/settlement/service/CaptureService.java) (`NOT_SUPPORTED`) → [`CaptureTransactionService.processCapture`](../../backend/src/main/java/com/donworry/settlement/service/CaptureTransactionService.java) (`REQUIRES_NEW`)

- `@ApplicationModuleListener`는 세 가지를 합친 것이다: Tx5가 **커밋된 뒤에만** 실행 (`@TransactionalEventListener`), **다른 스레드**에서 실행 (`@Async`), **새 트랜잭션**으로 실행 (`@Transactional(REQUIRES_NEW)`). Tx5가 롤백되면 매입은 아예 시작되지 않는다.
- 주문 이행 행을 잠그고, 같은 결제의 매입이 이미 있으면 내용이 같은지 확인한 뒤 그대로 돌려준다 (멱등).
- 매입 저장, 정산 예정금 생성([`SettlementService`](../../backend/src/main/java/com/donworry/settlement/service/SettlementService.java), `REQUIRED`로 참여), 주문 연결(`MANDATORY`), `CaptureCompleted` 발행 기록을 **한 트랜잭션**으로 커밋한다. 정산 예정금이 없는 매입이 남지 않는다.

**`NOT_SUPPORTED`로 한 번 감싼 이유:** 매입 두 개가 동시에 들어와 유니크 제약(`uk_captures_payment`)에 걸리면 그 트랜잭션은 못 쓰게 된다. `CaptureService`는 트랜잭션 밖에서 기다리다가, 실패한 트랜잭션이 끝난 뒤 **새 트랜잭션으로** 먼저 저장된 매입을 읽어 온다. Tx1의 재시도와 같은 이유다.

### Tx7 매입 완료 반영 — 결제를 `CAPTURED`로

[`CaptureCompletedListener`](../../backend/src/main/java/com/donworry/payment/listener/CaptureCompletedListener.java) → [`PaymentCaptureService.complete`](../../backend/src/main/java/com/donworry/payment/service/PaymentCaptureService.java) (`MANDATORY`)

- 리스너가 연 새 트랜잭션에 `MANDATORY`로 참여한다. 결제 행을 잠그고 `CAPTURED`로 바꾼다.
- 이미 `CAPTURED`면 다시 바꾸지 않고, 매입 시간 지표도 다시 기록하지 않는다 (재전달 대비).
- 예외를 삼키지 않는다. 삼키면 리스너가 성공한 것으로 보고 발행 기록이 "완료"로 바뀌어 다시 전달할 근거가 사라진다.

## 3. 상자 사이에서 서버가 죽으면?

트랜잭션을 나누면 "앞은 커밋됐고 뒤는 안 된" 중간 상태가 생긴다. 이 흐름은 요청의 `processingStage`와 이벤트 발행 기록으로 그 중간 상태를 표시해 둔다.

| 죽은 시점 | 남는 상태 | 이어지는 방법 |
| --- | --- | --- |
| Tx1 커밋 전 | 아무것도 없음 | 가맹점이 같은 키로 다시 보내면 새로 접수 |
| Tx1 후 ~ Tx4 전 | 결제 `PENDING`, 단계 `RECEIVED` | 같은 키로 POST → 저장된 평가 ID로 FDS 다시 호출 (FDS가 저장된 평가 반환) → 이어서 진행 |
| Tx4 후 ~ Tx5 전 | 단계 `EVALUATED` | 같은 키로 POST → 평가는 건너뛰고 승인부터 |
| Tx4에서 `ERROR` 저장 | 단계 `NEEDS_REVIEW` + 복구 작업 | 자동으로 진행하지 않음. 직원 재평가 경로로 |
| Tx5 후 ~ Tx6 전 | 결제 승인됨, `CaptureRequested` 발행 기록 **미완료** | 4절 "남은 점" 참고 |
| Tx6 중 실패 | 매입·정산 모두 롤백, 발행 기록 미완료 | 4절 "남은 점" 참고 |
| Tx6 후 ~ Tx7 전 | 매입·정산 예정금 있음, 결제는 아직 `PENDING`, `CaptureCompleted` 미완료 | 4절 "남은 점" 참고 |

같은 키 재전송은 `POST`에서만 이어서 진행한다. `GET` 조회는 상태를 바꾸지 않는다.

## 4. 남은 점

- **매입 이벤트는 자동으로 다시 보내지 않는다.** `spring.modulith.events.republish-outstanding-events-on-restart` 기본값은 `false`이고 `application.yml`에서도 켜지 않았다. 미완료 발행 기록을 자동으로 다시 보내는 장치는 환불([`PaymentRefundRedeliveryScheduler`](../../backend/src/main/java/com/donworry/payment/service/PaymentRefundRedeliveryScheduler.java))과 내부자 보고서 두 곳뿐이고, 둘 다 `FAILED`만 다시 보낸다. [`PaymentFdsDeliveryService`](../../backend/src/main/java/com/donworry/payment/service/PaymentFdsDeliveryService.java)도 다시 보내지만 직원이 요청할 때만 도는 수동 복구다. 그래서 `CaptureRequested` · `CaptureCompleted` · `PaymentHeld`가 미완료로 남으면 지금은 사람이 찾아서 처리해야 한다. 이 노트에서 본 세 곳의 받는 쪽은 같은 이벤트가 다시 와도 한 번만 반영하게 짜여 있다. 받는 곳 전체의 멱등 점검은 [#23](https://github.com/juhwanz/donworry_personal/issues/23), 앱 전체 공통 재전송 정책은 [#24](https://github.com/juhwanz/donworry_personal/issues/24)에서 다룬다.
- **카드 승인 호출이 결제 행 잠금 안에 있다.** Tx5에서 `PaymentAuthorizer.authorize`를 잠금을 잡은 채 부른다. 지금은 바로 성공을 돌려주는 [`MockPaymentAuthorizer`](../../backend/src/main/java/com/donworry/payment/service/MockPaymentAuthorizer.java)라서 문제가 없다. 실제 카드사 HTTP로 바꾸면 응답을 기다리는 동안 잠금과 DB 커넥션을 계속 잡는다. 그때는 FDS처럼 끊을지, 시간 초과(`TECHNICAL_FAILURE` → 승인 상태 `UNKNOWN`)를 어떻게 맞출지 다시 설계해야 한다.

## 5. 헷갈리기 쉬운 점

- **같은 클래스 안에서 `this.메서드()`로 부르면 전파 설정이 무시된다.** `@Transactional`은 Spring이 만든 프록시를 거칠 때만 동작한다. 그래서 접수(`PaymentRequestAdmissionService` → `PaymentRequestTransactionService`), 매입(`CaptureService` → `CaptureTransactionService`)을 **두 Bean으로 나눴다**. 재시도하는 쪽과 트랜잭션을 여는 쪽이 같은 클래스에 있으면 재시도가 같은 망가진 트랜잭션 안에서 돈다.
- **`REQUIRED`라고 항상 참여하는 것은 아니다.** 부른 쪽이 `NOT_SUPPORTED`면 참여할 트랜잭션이 없으니 새로 연다. Tx3 FDS 평가가 그렇다.
- **리스너의 트랜잭션은 하나가 아닐 수 있다.** Tx6에서는 리스너가 새 트랜잭션을 열지만, 바로 `CaptureService`의 `NOT_SUPPORTED`가 그것을 멈추고, `processCapture`가 또 새 트랜잭션을 연다. 실제 업무 데이터가 커밋되는 곳은 `processCapture`다.
- **`publishEvent`가 곧 실행은 아니다.** 커밋 후 리스너는 커밋돼야 실행된다. 트랜잭션 안에서 발행했다고 받는 쪽 데이터가 같이 커밋되는 것이 아니다. 같이 커밋되는 것은 **발행 기록**뿐이다.
- **`REQUIRES_NEW`가 많을수록 좋은 것은 아니다.** 나눌 때마다 3절 같은 중간 상태 표가 하나씩 늘고, 바깥 트랜잭션이 커넥션을 쥔 채 안쪽이 커넥션을 하나 더 쓴다. 이 흐름은 바깥을 `NOT_SUPPORTED`로 비워서 커넥션을 동시에 두 개 잡지 않게 했다.

## 6. 직접 확인해 보기

로컬에서만 아래 로그 수준을 켜고 결제 한 건을 보내면, 1절 그림의 상자가 로그로 보인다. 확인이 끝나면 설정을 되돌린다.

```yaml
logging.level:
  org.springframework.orm.jpa.JpaTransactionManager: DEBUG
  org.springframework.transaction: TRACE
```

| 로그 문구 | 뜻 |
| --- | --- |
| `Creating new transaction with name [...]` | 새 트랜잭션 시작 (Tx1, Tx2, Tx4, Tx5 …) |
| `Suspending current transaction` | `REQUIRES_NEW` · `NOT_SUPPORTED`가 진행 중인 것을 잠시 멈춤 |
| `Participating in existing transaction` | `REQUIRED` · `MANDATORY`가 참여 |
| `Committing JPA transaction` / `Rolling back` | 커밋 / 롤백 |

동시성 동작(이중 접수, 중복 매입)은 `cd backend && ./gradlew mariaDbTest`의 DB 통합 테스트가 확인한다.
