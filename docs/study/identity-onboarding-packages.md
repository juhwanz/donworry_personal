# identity 이용 신청 패키지 구조

[공부 노트 목차](README.md)

가맹점 이용 신청의 HTTP 요청부터 저장까지 따라가려면 `identity/onboarding/`에서 시작한다. 공개 신청은 `controller/MerchantApplicationController`에서 받아 `service/MerchantApplicationService` 등으로 넘긴다. 관리자 승인과 반려는 `controller/ApplicationReviewController`에서 받아 `service/ApplicationReviewService`로 넘긴다. 신청 상태와 토큰, 메일 이력은 같은 기능 패키지의 `entity/`와 `repository/`에 있다. [모듈 안 패키지 규칙](../modulith/03-module-structure.md#2-모듈-안-패키지-규칙)

## 계정 코드와 신청 코드가 만나는 곳

`AccountProvisioningService`는 계정을 만들 때 신청에 예약된 아이디인지 확인한다. `AdminAccountService`는 관리자 비밀번호 초기화 트랜잭션 안에서 기존 초기 비밀번호 설정 토큰을 폐기한다. 두 서비스는 신청 저장소에 접근하는 일을 `onboarding/service/ApplicationAccountService`에 맡긴다. 이 서비스는 신청 저장소만 사용하므로, 승인 서비스가 계정 발급 서비스를 호출해도 순환 주입이 생기지 않는다.

`ArchitectureTests`는 `onboarding/` 밖의 코드에서 신청 Entity·Repository를 직접 참조하는지를 검사한다. 다른 모듈이 이용하는 공개 Java 계약은 `identity/api/`에서 찾는다.

## 패키지를 옮길 때 확인할 코드

- `AuthExceptionHandler`는 공통 컨트롤러 패키지와 신청 컨트롤러 두 개를 대상으로 삼는다. 두 처리기가 같은 예외를 처리할 수 있으면 `@Order(-1)`이 붙은 `ApplicationExceptionHandler`가 먼저 처리한다.
- `MerchantApplicationRepository`와 `ApplicationMailDeliveryRepository`의 JPQL은 enum을 전체 클래스 이름으로 참조한다. 문자열 안의 패키지 경로도 함께 바꾸고 Spring 기동 시 쿼리 검증을 확인한다.
- `ApplicationApprovalHttpTests`는 승인 실패와 초기 비밀번호 정책 위반에서 HTTP 상태와 응답의 `code`를 함께 확인한다.
