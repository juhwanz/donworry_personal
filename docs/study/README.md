# 공부 노트

이 프로젝트 코드를 다시 읽으며 "왜 이렇게 짰는지"를 정리한 노트다.
설계 결정의 정본은 [ADR](../decisions/README.md)이고, 이 폴더는 그 결정이 코드에서 어떻게 보이는지 설명한다.

| 노트 | 한 줄 요약 |
| --- | --- |
| [DonWorry 코드에서 자주 만나는 문법과 표현](reading-donworry-code.md) | Java·Spring·SQL·TypeScript·React·Python·FastAPI 표현을 실제 코드와 함께 찾아본다 |
| [Repository와 JpaRepository](repository-vs-jparepository.md) | 빈 `Repository`를 상속해 기본 `delete`를 컴파일 단계에서 막는다 |
| [JPA 대신 JdbcTemplate으로 짠 Repository](jdbc-repository.md) | nonce는 로그 노출 방지, rate limit은 동시 요청에도 한 줄만 만들고 잠그려고 SQL을 직접 쓴다 |
| [identity 이용 신청 패키지 구조](identity-onboarding-packages.md) | 함께 바뀌는 신청 코드와 계층을 한 기능 패키지 안에 둔다 |
| [identity 로그인·세션·로그아웃](identity-session-authentication.md) | `AuthController`에서 CSRF, 내 정보 조회, 비밀번호 변경과 계정 락, 로그아웃 이력 저장을 따라간다 |
| [결제 한 건으로 읽는 로컬 모니터링](local-payment-monitoring.md) | HTTP 접수와 매입 완료를 따라가며 Micrometer, Actuator, Prometheus, Grafana의 역할을 익힌다 |
| [결제 한 건으로 읽는 트랜잭션 경계](payment-transaction-boundaries.md) | 접수부터 `CAPTURED`까지 7개 트랜잭션으로 나눈 이유와 전파 정책, 사이에서 죽었을 때 남는 상태를 그림으로 따라간다 |
