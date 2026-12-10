# DonWorry 코드에서 자주 만나는 문법과 표현

[공부 노트 목차](README.md)

처음 보는 코드에서 막힌 표현을 찾아보기 위한 노트다. 먼저 메서드 이름과 반환 타입을 보고, 첫 검증부터 마지막 반환 또는 저장까지 순서를 잡는다. 한 줄에 호출이 여러 개라면 안쪽 호출의 반환값을 임시 변수로 받아 두 줄로 풀어 본다. 막힌 호출만 정의로 들어가고, 돌아와서 원래 흐름을 이어 읽는다.

## Java 코드를 읽을 때

| 코드에서 보이는 표현 | 말로 읽는 법 |
| --- | --- |
| `public void change(...)` | 외부에서 호출할 수 있는 `change` 메서드다. `void`라서 호출한 쪽에 값을 돌려주지 않는다. `return;`은 여기서 실행을 끝낸다는 뜻이다. |
| `static SessionUser require(SessionUser user)` | 사용자 객체를 만들지 않고 `SessionUser.require(user)`로 부를 수 있다. `SessionUser`를 받아 같은 타입을 돌려준다. |
| `private final PasswordEncoder encoder` | 이 클래스 안에서 쓰는 `PasswordEncoder` 필드다. 생성 후 다른 참조로 바꿀 수 없다. |
| `List<T>`, `Set<T>`, `Map<K, V>`, `List.of(...)` | 순서가 있는 목록, 중복을 허용하지 않는 집합, 키로 값을 찾는 자료구조다. `List.of(...)`는 원소를 추가하거나 바꿀 수 없는 목록을 만든다. |
| `var session = request.getSession(false)` | 오른쪽 식을 보고 컴파일러가 `session`의 타입을 정한다. 여기서 `false`는 기존 세션이 없을 때 만들지 말라는 `getSession`의 옵션이다. |
| `record SessionUser(Long userId, ...)` | 데이터를 담는 타입이다. 컴파일러가 생성자와 접근자 등을 만든다. `user.userId()`가 `userId`를 읽는 호출이다. |
| `enum UserStatus`, `UserStatus.ACTIVE`, `role.name()` | 가능한 상태나 역할을 이름으로 정해 둔다. `ACTIVE`는 enum 값이고, `name()`은 선언에 적힌 이름 문자열을 돌려준다. |
| `implements Serializable`, `extends Repository<LoginHistory, Long>` | 클래스나 record의 `implements`는 인터페이스 계약을 따르고, 인터페이스의 `extends`는 다른 인터페이스를 상속한다. `<LoginHistory, Long>`은 엔티티와 ID의 타입이다. |
| `MeResponse.from(SessionUser.require(user))` | 안쪽의 `require(user)`부터 실행한다. 돌려받은 사용자로 `from(...)`이 응답 객체를 만든다. 안쪽에서 예외가 나면 바깥 호출은 실행되지 않는다. |
| `!ALLOWED.contains(path)`, `a && b`, `a \|\| b` | `!`는 반대, `&&`는 모두 참, `\|\|`는 하나라도 참이다. 앞 조건으로 결과가 정해지면 뒷조건을 보지 않는다. `authentication != null && authentication.isAuthenticated()`가 그 예다. |
| `authentication.getPrincipal() instanceof SessionUser user` | 실제 타입이 `SessionUser`인지 검사한다. 맞으면 그 객체를 뒤의 조건에서 `user`로 쓸 수 있다. |
| `all ? LogoutScope.ALL : LogoutScope.CURRENT` | `all`이 참이면 왼쪽 값, 거짓이면 오른쪽 값을 고른다. |
| `for (var session : sessions)`, `continue`, `break` | 컬렉션에서 요소를 하나씩 꺼낸다. `continue`는 다음 요소로 넘어가고, `break`는 반복을 끝낸다. |
| `switch (...) { case ... -> ... }` | 값이나 타입에 해당하는 가지를 골라 실행한다. `return switch (...)`라면 선택한 가지가 만든 값을 반환한다. |
| `sealed interface MlScoreOutcome` | 허용된 구현 타입을 제한한다. 여기서는 성공·재시도 가능·요청 거절·서비스 이용 불가를 각각 record로 표현한다. |
| `throw new ...`, `try / catch / finally` | `throw`는 예외를 던져 현재 흐름을 중단한다. `catch`는 맞는 예외를 처리한다. `finally`는 정상 종료와 예외 종료 양쪽에서 정리 작업을 할 때 쓴다. |
| `.findById(id).orElseThrow(() -> new ...)` | 저장소가 돌려준 `Optional`에 값이 있으면 꺼내고, 없으면 람다로 예외를 만들어 던진다. |
| `() -> { ... }`, `status -> { ... }` | 나중에 호출할 동작을 인자로 넘긴다. 왼쪽은 받는 값, 오른쪽은 할 일이다. `withAccount`에 넘긴 동작은 계정 락 안에서, `executeWithoutResult`에 넘긴 동작은 트랜잭션 안에서 실행된다. |
| `SomeException::new`, `SessionUser::userId` 같은 `::` | 생성자나 메서드를 나중에 호출할 동작으로 넘기는 메서드 참조다. `SomeException::new`는 인자 없는 문맥에서 `() -> new SomeException()`처럼 읽으면 된다. |
| `.stream().filter(...).map(...).toList()` | 여러 값을 차례로 처리한다. `filter`는 남길 값을 고르고, `map`은 각 값을 바꾼다. 마지막의 `toList()`나 `findFirst()`에서 결과를 꺼낸다. |
| `synchronized` | 같은 JVM에서 같은 락 객체를 쓰는 스레드가 한 번에 하나씩 실행된다. 블록을 빠져나갈 때 락이 풀린다. |

코드 예시를 바로 찾을 때는 [SessionUser.java](../../backend/src/main/java/com/donworry/identity/security/SessionUser.java), [MeResponse.java](../../backend/src/main/java/com/donworry/identity/dto/MeResponse.java), [PasswordChangeService.java](../../backend/src/main/java/com/donworry/identity/service/PasswordChangeService.java), [ForcedPasswordChangeFilter.java](../../backend/src/main/java/com/donworry/identity/security/ForcedPasswordChangeFilter.java), [MlScoreOutcome.java](../../backend/src/main/java/com/donworry/investigation/report/client/MlScoreOutcome.java), [FdsBlocklistService.java](../../backend/src/main/java/com/donworry/fds/service/FdsBlocklistService.java)를 본다.

## Spring과 Lombok에서 코드 밖에서 일어나는 일

### 객체 생성과 HTTP 요청

| 표현 | 어떤 일이 일어나나 |
| --- | --- |
| `@Service`, `@Component`, `@Repository`, `@RestController` | Spring이 관리할 객체를 표시한다. `@RestController`는 컨트롤러 메서드가 돌려준 값을 응답 본문으로 쓰는 방식도 지정한다. |
| `@RequiredArgsConstructor`, `private final AuthService authService` | Lombok이 필요한 필드를 받는 생성자를 만든다. Spring은 그 생성자를 통해 `AuthService` 객체를 넣어 준다. |
| `@Builder`, `.builder().userId(...).build()`, `.toBuilder()` | Lombok이 필드 이름으로 값을 채운 뒤 객체를 만드는 코드를 생성한다. `@Builder(toBuilder = true)`는 기존 값으로 채운 빌더도 제공한다. |
| `@Slf4j`, `log.info("... userId={}", id)` | Lombok이 `log`를 만든다. `{}` 자리에 뒤의 인자가 순서대로 표시된다. |
| `@RequestMapping("/api/auth")`, `@GetMapping("/me")`, `@PostMapping("/login")` | 클래스의 공통 주소와 메서드 주소가 합쳐진다. HTTP 메서드까지 맞으면 해당 메서드가 호출된다. |
| `@PathVariable`, `@RequestParam`, `@RequestBody` | 각각 주소 경로의 값, 주소 뒤 쿼리 값, 요청 본문을 인자로 받는다. `@RequestBody LoginRequest`는 JSON을 자바 객체로 읽는 곳이다. |
| `@Valid`, `@NotBlank`, `@Size` | `@Valid`가 DTO에 선언된 제약을 검사하도록 한다. JSON 변환 오류와 변환 후 제약 위반은 서로 다른 예외로 처리될 수 있다. |
| `@AuthenticationPrincipal SessionUser user` | 현재 Spring Security 인증의 principal을 메서드 인자로 받는다. `SessionUser.require(user)`는 이 값이 비어 있는 상황을 검사한다. |
| `HttpServletRequest`, `HttpServletResponse` | 들어온 요청과 나갈 응답을 읽거나 설정하는 객체다. `request.getServletPath()`는 요청 경로를 읽고 `response.setHeader(...)`는 응답 헤더를 설정한다. |
| `MeResponse`, `ResponseEntity<T>`, `@ResponseStatus(NO_CONTENT)` | 응답 DTO는 본문으로 직렬화된다. `ResponseEntity`로 상태·헤더·본문을 지정할 수 있고, `@ResponseStatus`로 정상 처리 상태 코드를 지정할 수 있다. `204`는 본문이 비어 있는 성공 응답이다. |
| `@RestControllerAdvice`, `@ExceptionHandler`, `ProblemDetail` | 해당 컨트롤러 처리 중 예외가 발생하면 지정된 처리기가 HTTP 상태와 오류 본문으로 바꾼다. 필터에서 직접 만든 응답은 필터 코드와 `SecurityConfig`를 따라간다. |
| `chain.doFilter(...)`, `writer.write(...); return;` | 전자는 요청을 다음 필터에 넘긴다. 후자는 응답을 쓰고 현재 필터의 실행을 끝낸다. |

관련 예시와 세션 흐름은 [AuthController.java](../../backend/src/main/java/com/donworry/identity/controller/AuthController.java), [LoginRequest.java](../../backend/src/main/java/com/donworry/identity/dto/LoginRequest.java), [AuthExceptionHandler.java](../../backend/src/main/java/com/donworry/identity/controller/AuthExceptionHandler.java), [AdminAccountController.java](../../backend/src/main/java/com/donworry/identity/controller/AdminAccountController.java), [identity 로그인·세션·로그아웃](identity-session-authentication.md)에 있다.

### 저장, 트랜잭션, 이벤트

| 표현 | 어떤 일이 일어나나 |
| --- | --- |
| `@Entity`, `@Table`, `@Id`, `@Column`, `@Enumerated(EnumType.STRING)` | JPA에 어떤 클래스를 어떤 테이블로 매핑할지 알려준다. ID와 컬럼 이름, enum 저장 방식은 관련 Flyway SQL과 같이 확인한다. |
| `findById`, `findByUserIdAnd...`, `saveAndFlush` | Spring Data가 구현을 연결하는 저장소 메서드다. 파생 조회는 메서드 이름의 필드와 조건을 읽으면 된다. `saveAndFlush`는 저장 처리 후 대기 중인 변경을 DB로 보내고, 최종 커밋은 트랜잭션이 정한다. |
| `@Query`, `nativeQuery = true`, `:name`, `?` | JPQL은 엔티티와 필드를, 네이티브 SQL은 테이블과 컬럼을 대상으로 한다. `:name`은 이름으로 연결하는 파라미터이고, `JdbcTemplate`의 `?`는 뒤에 넘긴 값과 순서대로 연결한다. |
| `@Modifying`, `Page<T>`, `Pageable` | `@Modifying`은 `@Query`의 수정·삭제 쿼리를 실행할 때 쓴다. `Pageable`은 페이지·크기·정렬 요청이고, `Page<T>`에는 조회 내용과 전체 건수 등 페이지 정보가 있다. |
| `@Transactional`, `readOnly = true` | Spring이 트랜잭션 경계를 정한다. 기본 프록시 방식에서는 Spring이 관리하는 프록시를 거치는 호출을 따라가야 적용 여부를 알 수 있다. `readOnly`는 조회용 힌트다. |
| `TransactionTemplate`, `PROPAGATION_REQUIRES_NEW`, `executeWithoutResult(...)` | 코드를 실행할 위치에서 트랜잭션 경계를 정한다. `REQUIRES_NEW`면 바깥 트랜잭션이 있어도 별도의 트랜잭션을 열고, 정상적인 `executeWithoutResult` 호출에서는 콜백이 끝난 뒤 커밋한다. |
| `user.changePasswordHash(...)` 뒤에 `save(...)` 호출이 없음 | 트랜잭션 안에서 조회한 엔티티는 JPA가 관리한다. 필드 변경을 감지해 커밋 과정에서 DB에 반영할 수 있다. |
| `@Lock(PESSIMISTIC_WRITE)`, `SELECT ... FOR UPDATE` | 조회할 때 DB 잠금을 얻어 충돌하는 트랜잭션을 기다리게 한다. 잠금은 커밋이나 롤백까지 유지된다. Java `synchronized`는 JVM 메모리의 락을 사용한다. |
| `@TransactionalEventListener`, `@ApplicationModuleListener` | 이벤트가 발행될 때 호출되는 곳이다. `@TransactionalEventListener`는 기본적으로 커밋 뒤에 실행된다. `@ApplicationModuleListener`는 Spring Modulith의 비동기 트랜잭션 이벤트 리스너이며, 개별 리스너의 트랜잭션 옵션도 확인한다. |
| `package-info.java`, `allowedDependencies`, `api/` | 모듈 이름과 허용 의존을 찾는 곳이다. 다른 모듈로 넘어가는 Java 호출은 대상 모듈의 공개 `api/`부터 읽는다. |

관련 예시와 규칙은 [LoginHistory.java](../../backend/src/main/java/com/donworry/identity/entity/LoginHistory.java), [LoginHistoryRepository.java](../../backend/src/main/java/com/donworry/identity/repository/LoginHistoryRepository.java), [CasePaymentRepository.java](../../backend/src/main/java/com/donworry/investigation/repository/CasePaymentRepository.java), [SecurityCaseRepository.java](../../backend/src/main/java/com/donworry/investigation/repository/SecurityCaseRepository.java), [InvestigationAfterCommitListener.java](../../backend/src/main/java/com/donworry/investigation/service/InvestigationAfterCommitListener.java), [PaymentHeldListener.java](../../backend/src/main/java/com/donworry/investigation/listener/PaymentHeldListener.java), [모듈 의존과 이벤트](../modulith/04-dependency-and-events.md)에 있다.

## SQL과 Flyway

| 표현 | 말로 읽는 법 |
| --- | --- |
| `SELECT ... FROM ... WHERE ...`, `JOIN`, `ORDER BY`, `LIMIT` | 어떤 행을 읽는지 `WHERE`와 `JOIN`으로 잡고, `ORDER BY`와 `LIMIT`으로 어떤 순서로 몇 행을 꺼내는지 본다. `LEFT JOIN`은 오른쪽에 대응 행이 없어도 왼쪽 행을 남긴다. |
| `INSERT`, `UPDATE ... SET ... WHERE ...`, `DELETE ... WHERE ...` | 각각 새 행 추가, 조건에 맞는 행 변경, 조건에 맞는 행 삭제다. 수정과 삭제는 영향받는 행의 범위를 `WHERE`에서 먼저 확인한다. |
| `PRIMARY KEY`, `FOREIGN KEY`, `UNIQUE`, `CHECK`, `INDEX` | 각각 행의 식별자, 참조 데이터의 존재 제약, 중복 제한, 허용 조건, 검색용 인덱스다. 예를 들어 로그인 이력은 `login_reference`와 `event_type`의 조합이 중복되지 않게 한다. |
| `INSERT ... ON DUPLICATE KEY UPDATE` | 삽입이 유일 키나 기본 키와 충돌하면 지정된 갱신을 한다. 신청 횟수 제한 코드에서는 이미 있는 행의 값을 그대로 두는 식으로 한 행을 확보한다. |
| `V<시각>__<설명>.sql`, `CREATE TABLE`, `ALTER TABLE` | Flyway가 적용하는 스키마 변경 파일이다. 현재 스키마를 읽을 때는 해당 테이블의 생성 파일과 이후 변경 파일을 함께 본다. |

실제 예시는 [로그인 이력 생성 SQL](../../backend/src/main/resources/db/migration/V20261025_201559__create_login_histories.sql), [JdbcTemplate 공부 노트](jdbc-repository.md), [Flyway 안내](../flyway/05-guide.md)에 있다.

## TypeScript와 React

| 표현 | 말로 읽는 법 |
| --- | --- |
| `import type`, `export type`, `AuthUser` | 타입만 가져오거나 외부에서 쓸 타입을 선언한다. TypeScript 타입은 빌드 시 검사에 쓰이며 서버 응답을 실행 중 검증하지는 않는다. |
| `role: 'ADMIN' \| 'OPERATOR' \| 'SECURITY_STAFF'`, `number \| null`, `value?` | 허용된 값 중 하나, 또는 비어 있을 수 있는 값을 표현한다. `value?`는 필드 자체가 빠질 수도 있다는 뜻이다. |
| `api<AuthUser>(...)`, `Promise<AuthUser>`, `api<void>(...)` | 타입 인자로 기대하는 결과 형태를 지정한다. `Promise`는 나중에 성공하거나 실패할 작업이다. `void`는 호출자가 사용할 반환값이 없음을 표시한다. |
| `async`, `await`, `.then(...).catch(...)` | `async` 함수는 `Promise`를 돌려준다. 함수 안에서 `await`는 해당 작업의 결과를 기다린다. `.then`과 `.catch`도 성공과 실패를 이어서 처리하는 방식이다. |
| `const getMe = () => ...`, `{ loginId, password }`, `{ ...init, headers }` | 화살표 함수, 변수명 그대로 객체 필드를 만드는 단축 표현, 기존 객체의 필드를 펼친 뒤 `headers`를 지정하는 표현이다. |
| `init?.signal?.aborted`, `clientIp ?? '확인 불가'` | `?.`는 중간 값이 `null` 또는 `undefined`면 더 읽지 않는다. `??`는 왼쪽 값이 `null` 또는 `undefined`일 때 기본값을 쓴다. |
| `unknown`, `typeof ...`, `'code' in fields`, `instanceof ApiError`, `as T` | `unknown`은 사용 전에 실제 값을 검사해야 하는 타입이다. `typeof`, `in`, `instanceof`로 범위를 좁힐 수 있다. `as T`는 TypeScript에 타입으로 취급해 달라는 표시이며 실제 변환이나 검증을 수행하지 않는다. |
| `<Button onClick={...}>`, `{조건 ? A : B}` | JSX로 화면과 속성을 정의한다. 중괄호는 자바스크립트 식을 넣는 곳이고, 조건식으로 보여줄 화면을 고른다. |
| `const [value, setValue] = useState(...)`, `setRevision((r) => r + 1)` | 화면의 상태와 갱신 함수를 꺼낸다. 함수 형태의 갱신은 이전 값을 받아 다음 값을 계산한다. |
| `useEffect(() => { ...; return cleanup }, [key])` | 화면이 반영된 뒤 외부 요청·구독 등을 연결한다. `key`가 바뀌면 이전 작업을 정리하고 새 작업을 실행하며, 화면에서 빠질 때도 정리한다. `LatestLogin`은 진행 중인 요청을 취소한다. |
| `useContext`, `useSyncExternalStore`, `useAuth()` | 상위에서 제공한 인증 저장소를 읽고 그 변화를 구독한다. `useAuth()`는 화면이 인증 상태와 저장소를 가져오는 프로젝트의 훅이다. |

로그인은 [auth.ts](../../frontend/src/api/auth.ts)에서 시작해 [client.ts](../../frontend/src/api/client.ts)의 HTTP 요청과 응답 처리로 이어진다. 화면 예시는 [AuthUser 타입](../../frontend/src/types/auth.ts), [useAuth.ts](../../frontend/src/auth/useAuth.ts), [LatestLogin.tsx](../../frontend/src/auth/LatestLogin.tsx)에 있다.

## Python과 FastAPI

| 표현 | 말로 읽는 법 |
| --- | --- |
| `def accept(request: InvestigationRequest, service: Service) -> InvestigationResult:` | 함수의 인자와 반환 타입 힌트를 적는다. 들여쓰기 된 줄이 함수 본문이다. FastAPI는 이 타입 정보를 요청 처리에 사용한다. |
| `str \| None = None`, `list[TraceStep]`, `dict[str, str]`, `Literal[...]` | 값이 없을 수 있고 기본값은 `None`이라는 선언, 리스트의 요소 타입, 딕셔너리의 키·값 타입, 허용하는 값 목록이다. |
| `[row.model_dump() for row in history]`, `**kwargs` | 앞 표현을 반복해 새 리스트를 만드는 리스트 컴프리헨션과, 이름 있는 인자를 모으거나 다른 호출에 펼쳐 넘기는 문법이다. |
| `class InvestigationRequest(BaseModel)`, `model_validate(...)`, `model_dump()` | Pydantic 모델로 경계의 데이터 형태를 정의한다. `model_validate`는 입력을 검증해 모델을 만들고, `model_dump`는 모델을 딕셔너리로 내보낸다. |
| `@router.post(...)`, `APIRouter(prefix=...)`, `@app.get(...)` | 데코레이터로 함수를 HTTP 경로에 연결한다. 라우터의 `prefix`와 각 함수에 적은 경로를 합쳐 실제 주소를 읽는다. |
| `Annotated[InvestigationService, Depends(get_service)]`, `Header(alias=...)` | FastAPI에 서비스 인자를 어디서 얻을지 알려준다. `Header`는 지정한 HTTP 헤더를 읽는다. |
| `raise HTTPException(...)`, `try / except` | 예외를 던지고, 지정된 예외를 잡는 문법이다. FastAPI는 `HTTPException`을 HTTP 오류 응답으로 변환한다. |
| `async def`, `await`, `@asynccontextmanager`, `yield` | 비동기 작업을 정의하고 결과를 기다린다. 서버의 `lifespan`에서는 `yield` 앞이 시작 작업, 뒤가 종료 시 실행할 작업을 두는 위치다. |
| `TypedDict`, `@dataclass`, `Protocol` | 딕셔너리의 키와 값 타입을 적고, 데이터 클래스의 생성자 등을 만들고, 구현체가 제공할 메서드 형태를 정의하는 표현이다. AI 서버에서는 그래프 상태와 `LlmClient` 경계에서 볼 수 있다. |

조사 요청은 [investigation_controller.py](../../ai-server/app/controller/investigation_controller.py) → [investigation_service.py](../../ai-server/app/service/investigation_service.py)에서 따라갈 수 있다. 데이터 형태는 [investigation.py](../../ai-server/app/schemas/investigation.py), 서버 시작은 [main.py](../../ai-server/app/main.py), 조사 단계와 LLM 경계는 [graph.py](../../ai-server/app/agent/graph.py)와 [llm.py](../../ai-server/app/agent/llm.py)에 있다.

## 동작이 헷갈릴 때 테스트 읽기

| 영역 | 어디부터 확인하나 |
| --- | --- |
| Java | `@Test` 안에서 입력 준비 → 호출 → 검증을 찾는다. 서비스 테스트에서 실패 조건을, HTTP 테스트에서 요청·상태 코드·응답을 본다. MariaDB에 의존하는 검사는 `mariaDbTest`로 분리되어 있다. [PasswordChangeServiceTests.java](../../backend/src/test/java/com/donworry/identity/service/PasswordChangeServiceTests.java) · [PasswordChangeHttpTests.java](../../backend/src/test/java/com/donworry/identity/security/PasswordChangeHttpTests.java) |
| TypeScript | `test(...)` 이름을 보고 어떤 동작인지 찾은 뒤, fake API와 `assert`가 확인하는 값을 본다. [authStore.test.ts](../../frontend/tests/authStore.test.ts) · [csrf.test.ts](../../frontend/tests/csrf.test.ts) |
| Python | `def test_...`를 찾고, fixture나 fake에서 어떤 입력을 주는지와 `assert`가 요구하는 결과를 본다. [test_investigation_flow.py](../../ai-server/tests/test_investigation_flow.py) |

비밀번호 변경을 예로 들면 **로그인 사용자 확인 → 락 획득 → 기존 세션 확인 → 트랜잭션과 커밋 → 나머지 세션 만료 → 락 해제**를 코드에서 짚고, 커밋에 실패하면 어느 줄을 건너뛰는지 보면 된다. 같은 방식으로 낯선 메서드의 성공 경로 하나와 실패 경로 하나를 따라가면 문법이 실제 동작으로 연결된다.
