# identity 로그인·세션·로그아웃

[공부 노트 목차](README.md)

DonWorry에서는 `AuthController`에서 CSRF 토큰 발급, 로그인, 내 정보 조회, 비밀번호 변경, 전체 로그아웃 흐름을 따라갈 수 있다.

### HTTP 요청이 컨트롤러에 도착하는 과정

- Nginx를 앞에 두면 Nginx가 HTTP 요청을 받고 API 요청을 Tomcat으로 전달한다. Tomcat은 WAS로서 서블릿을 실행하고, Spring MVC의 `DispatcherServlet`이 맞는 컨트롤러 메서드를 찾아 호출한다.
- 브라우저가 Tomcat에 직접 요청하는 구성에서는 Tomcat이 HTTP 요청을 받는 역할도 한다. Thymeleaf는 서버에서 HTML을 만드는 템플릿 엔진이라 두 구성에서 모두 쓸 수 있다.
- 서블릿은 요청을 처리하는 자바 객체다. `HttpServlet`은 HTTP 서블릿의 기반 클래스다. 컨트롤러 인자의 `HttpServletResponse`는 Tomcat이 준비하고 Spring MVC가 넘겨주는 **현재 요청의 응답 객체**다. `response.setHeader(...)`를 호출하면 이 응답의 헤더를 설정한다.

### `csrf()`는 토큰을 쿠키로 받을 수 있게 한다

- CSRF는 브라우저가 세션 쿠키를 자동으로 붙이는 상황을 이용해 다른 사이트가 피해자 대신 요청을 보내는 공격이다. DonWorry 프론트는 `XSRF-TOKEN` 쿠키의 값을 읽어 상태를 바꾸는 요청의 `X-XSRF-TOKEN` 헤더에 담는다. Spring Security 필터가 이 토큰을 검증한다.
- `GET /api/auth/csrf`에서 `token.getToken()`을 호출하면 Spring Security가 미뤄 둔 토큰 조회를 수행한다. 기존 토큰이 있으면 읽고, 없으면 생성해 응답의 `Set-Cookie` 헤더에 `XSRF-TOKEN`을 담는다. **지연 생성**은 실제로 토큰 값이 필요해질 때까지 생성을 미룬다는 뜻이다.
- `@ResponseStatus(HttpStatus.NO_CONTENT)`는 정상 처리 시 응답 본문이 없는 `204 No Content`를 보낸다. `204` 응답에도 헤더를 담을 수 있다. `Cache-Control: no-store`는 브라우저나 프록시가 이 응답을 캐시에 저장하지 않도록 하는 헤더다.

### `login()`과 `me()`가 주고받는 값

- `login()`의 `@RequestBody LoginRequest input`은 프론트의 로그인 JSON을 Spring MVC가 `LoginRequest` 객체로 변환해 넘긴다는 뜻이다. `@Valid`는 DTO에 선언된 입력 조건을 검사한다.
- `GET /api/auth/me`는 현재 세션의 사용자 정보를 돌려준다. Spring Security의 `@AuthenticationPrincipal`이 현재 인증에서 `SessionUser`를 읽어 인자로 넘기고, 컨트롤러의 `return authService.me(user);`는 서비스가 만든 응답을 반환한다.
- 서비스의 `MeResponse.from(SessionUser.require(user))`는 안쪽부터 읽는다. `require(user)`는 사용자가 있으면 받은 객체를 그대로 반환하고, `null`이면 `AUTHENTICATION_REQUIRED` 예외를 던진다. `from(...)`은 반환받은 사용자의 ID, 이름, 역할과 권한 등을 `MeResponse`로 만든다.
- `me()`가 정상적으로 반환하면 Spring MVC가 HTTP 상태 코드 `200 OK`를 붙이고 `MeResponse`를 JSON 본문으로 보낸다. 인증이 없으면 `401 Unauthorized`로 응답한다.
- 같은 세션에서 내 정보 조회와 로그아웃이 겹칠 수 있다. 조회 요청이 인가 필터를 통과한 뒤 로그아웃 요청이 공유 `SecurityContext`의 인증을 비우면, `@AuthenticationPrincipal`이 `null`을 전달할 수 있다. `SessionUser.require(user)`가 이 경우에도 인증 오류로 처리한다.

### `logoutAll()`의 세션 종료와 DB 이력 저장

1. `userSessionService.logoutAll(...)`은 사용자의 등록된 세션을 만료 표시하고, 현재 요청의 세션을 로그아웃 핸들러에서 무효화한다. 다른 세션은 이후 요청에서 만료 상태로 처리된다.
2. `loginHistories.logout(user, true, request)`는 `LoginHistoryService`에 로그아웃 이력을 남기는 호출이다. `true`는 전체 로그아웃(`ALL`), `false`는 현재 세션 로그아웃(`CURRENT`)을 뜻한다.
3. 레포지토리 호출을 보려면 `logout()` 안의 `record(...)`로 들어가면 된다. `LoginHistory.record(...)`로 이력 객체를 만들고, `independent().executeWithoutResult(status -> histories.saveAndFlush(history))`에서 `LoginHistoryRepository`를 호출한다. 이 줄이 새 트랜잭션에서 `login_histories`에 저장하는 경로다. 저장 중 오류가 나면 이력 서비스에서 처리하므로 먼저 끝낸 세션 로그아웃 결과는 유지된다.

## 비밀번호 변경과 세션 정리

`POST /api/auth/password`는 현재 비밀번호를 확인하고, 새 비밀번호를 저장한 뒤 지금 요청한 세션만 유지한다. `PasswordChangeService.change()`를 위에서부터 읽으면 다음 순서다. [PasswordChangeService.java](../../backend/src/main/java/com/donworry/identity/service/PasswordChangeService.java)

1. **로그인 사용자를 확인하고 계정 락을 잡는다.** `SessionUser.require(current)`로 로그인 사용자가 있는지 확인한다. `withAccount(current.loginId(), () -> { ... })`가 락을 획득한 뒤 중괄호 안의 코드를 실행한다.
2. **락을 잡은 상태에서 기존 세션을 확인한다.** `request.getSession(false)`로 현재 요청의 세션을 가져온다. 없으면 새 세션을 만들지 않고 인증 오류로 처리한다. 있으면 `session.getId()`로 세션 ID를 읽고, `sessions.requireActive(current.userId(), sessionId)`로 현재 사용자에게 속한 만료되지 않은 세션인지 확인한다.
3. **새 트랜잭션을 열고 비밀번호를 변경한다.** `PROPAGATION_REQUIRES_NEW`는 바깥 트랜잭션이 있어도 별도의 트랜잭션을 시작하라는 설정이다. `executeWithoutResult(...)` 안에서 활성 계정을 조회하고, `encoder.matches(...)`로 현재 비밀번호를 확인하고, `policy.validate(...)`로 새 비밀번호를 검사한다. 강제 변경 중에는 임시 비밀번호 재사용도 거절한다. `user.changePasswordHash(encoder.encode(input.newPassword()))`로 새 해시를 설정하고 DB의 강제 변경 표시를 끈다. JPA가 관리 중인 엔티티의 변경을 감지해 커밋할 때 반영하므로 별도의 `save(...)` 호출이 필요 없다.
4. **커밋 성공 뒤 다른 세션만 만료한다.** `executeWithoutResult(...)` 호출이 정상적으로 끝나면 이 트랜잭션의 커밋까지 끝난 상태다. `expireAllExcept(...)`는 방금 읽은 세션 ID를 가진 현재 세션을 유지하고 나머지를 만료 표시한다. 필요하면 현재 세션에 남아 있는 강제 변경 표시도 끈다. [UserSessionService.java](../../backend/src/main/java/com/donworry/identity/service/UserSessionService.java)
5. **계정 락을 푼다.** 세션 정리 후 `withAccount(...)` 블록을 빠져나오면 락이 풀린다. 트랜잭션 처리나 커밋에서 예외가 나면 세션 정리 줄을 건너뛰고 블록을 빠져나가며 락이 풀린다.

### 옛 비밀번호로 인증한 로그인이 뒤늦게 등록되는 경우

휴대폰에서 비밀번호를 바꾸는 동안 노트북에서 옛 비밀번호로 로그인한다고 생각해 보자. 노트북이 비밀번호 검사만 통과한 상태에서 휴대폰이 새 비밀번호를 저장하고 기존 세션을 정리하면, 아직 등록하지 않은 노트북 세션은 정리 대상에 없다. 노트북이 그 뒤에 세션을 등록하면 옛 비밀번호로 인증한 세션이 살아남는다.

로그인과 비밀번호 변경은 같은 계정 락을 사용한다. 로그인이 먼저라면 세션 등록까지 마치고 나서 비밀번호 변경이 진행되므로, 방금 등록한 세션도 만료 대상에 들어간다. 비밀번호 변경이 먼저라면 로그인은 변경이 끝난 뒤에 비밀번호를 확인하므로 옛 비밀번호로는 실패한다. [AuthService.java](../../backend/src/main/java/com/donworry/identity/service/AuthService.java) · [ADR-0022](../decisions/0022-self-service-password-change.md#로그인과-변경의-순서-보장)

### Java 락과 DB 락의 범위

| 락 | 누가 기다리나 | 언제 풀리나 |
| --- | --- | --- |
| Java `synchronized` | 같은 JVM에서 같은 락 객체를 잡으려는 스레드 | `synchronized` 블록을 벗어날 때 |
| `SELECT ... FOR UPDATE` | 같은 DB에서 같은 행에 대해 충돌하는 락을 요청한 트랜잭션. 앱 인스턴스가 달라도 적용된다 | 그 트랜잭션이 커밋되거나 롤백될 때 |

DonWorry의 순서는 **Java 락 획득 → 새 비밀번호 저장·커밋 → 앱 메모리에서 세션 정리 → Java 락 해제**다. 비밀번호 저장 트랜잭션의 행 락은 커밋할 때 풀린다. DB를 이용해 같은 순서를 보장하려면 로그인과 세션 등록을 어떻게 함께 제어할지 추가 설계가 필요하다. 현재 `AccountLockService`는 단일 JVM의 메모리 세션을 전제로 하므로, 같은 물리 서버라도 JVM이 두 개면 락을 공유하지 않는다. [AccountLockService.java](../../backend/src/main/java/com/donworry/identity/service/AccountLockService.java) · [ADR-0022](../decisions/0022-self-service-password-change.md)

### 임시 비밀번호로 로그인하면 어떤 요청이 막히나

관리자가 비밀번호를 초기화하면 계정에 임시 비밀번호가 저장되고 `passwordChangeRequired`가 `true`가 된다. 사용자는 임시 비밀번호로 로그인할 수 있다. 로그인한 다음 거래 내역처럼 `ALLOWED` 목록에 없는 API를 요청하면 `ForcedPasswordChangeFilter`가 `403 Forbidden`과 `AUTH_008`을 응답한다. 비밀번호 변경 경로인 `/api/auth/password`는 `ALLOWED`에 있으므로 이 필터를 통과한다. [AdminAccountService.java](../../backend/src/main/java/com/donworry/identity/service/AdminAccountService.java) · [ForcedPasswordChangeFilter.java](../../backend/src/main/java/com/donworry/identity/security/ForcedPasswordChangeFilter.java)

필터의 `if`는 다음 조건이 **모두** 맞는지 확인한다.

1. 경로가 `/api/`로 시작하고 `ALLOWED`에 없다.
2. 인증 정보가 있고 인증된 상태다.
3. 인증 정보 안의 사용자가 `SessionUser`이고, 그 사용자의 `passwordChangeRequired()`가 `true`다. `instanceof SessionUser user`에서 타입을 확인하면서 `user` 변수로 꺼낸다.

조건이 모두 맞으면 오류를 쓰고 `return`으로 요청 처리를 여기서 멈춘다. 그 외에는 `chain.doFilter(...)`로 다음 필터에 넘겨 이후 권한 검사 등이 이어진다. 비밀번호 변경에 성공하면 DB와 현재 세션의 `passwordChangeRequired`를 끈다. 다음 요청부터는 강제 변경 조건에 걸리지 않는다. [AuthErrorCode.java](../../backend/src/main/java/com/donworry/identity/security/AuthErrorCode.java) · [PasswordChangeService.java](../../backend/src/main/java/com/donworry/identity/service/PasswordChangeService.java)

## 찾아볼 코드

- [AuthController.java](../../backend/src/main/java/com/donworry/identity/controller/AuthController.java) · [프론트의 CSRF 쿠키 읽기](../../frontend/src/api/csrf.ts)
- [AuthService.java](../../backend/src/main/java/com/donworry/identity/service/AuthService.java) · [SessionUser.java](../../backend/src/main/java/com/donworry/identity/security/SessionUser.java) · [MeResponse.java](../../backend/src/main/java/com/donworry/identity/dto/MeResponse.java)
- [UserSessionService.java](../../backend/src/main/java/com/donworry/identity/service/UserSessionService.java) · [LoginHistoryService.java](../../backend/src/main/java/com/donworry/identity/service/LoginHistoryService.java) · [LoginHistoryRepository.java](../../backend/src/main/java/com/donworry/identity/repository/LoginHistoryRepository.java)
