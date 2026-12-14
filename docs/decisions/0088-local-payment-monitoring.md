# ADR-0088 로컬 결제 모니터링

- 상태 — 제안
- 관련 — 개인 저장소 [#13](https://github.com/juhwanz/donworry_personal/issues/13)

## 배경

서명 결제 POST의 응답과 자동 매입 결과는 각각 다른 시점에 관측된다. 부하 기준선을 측정할 때 요청 응답이 느려진 경우와 응답 이후 매입 처리가 밀리는 경우를 구분할 수 있어야 한다.

## 결정

- Spring Boot Actuator와 Micrometer의 HTTP·JVM·HikariCP 지표를 Prometheus가 5초 간격으로 수집한다. Grafana 데이터 소스와 대시보드를 저장소에서 프로비저닝한다. [Spring Boot Actuator](https://docs.spring.io/spring-boot/reference/actuator/endpoints.html) · [Grafana 프로비저닝](https://grafana.com/docs/grafana/latest/administration/provisioning/)
- 로컬 모니터링 프로파일의 별도 관리 포트에서 수집 계정으로 인증한 `GET /actuator/prometheus`만 허용한다. 관리 포트는 Compose 프로젝트 내부에서 접근한다. 대시보드, Prometheus UI, 결제 HTTP 포트는 호스트 루프백에 바인딩한다.
- 자동 매입 시간은 접수 트랜잭션에서 최초 `PENDING` 행을 만들며 저장한 `payments.created_at`부터 결제가 처음 `CAPTURED`로 바뀌는 트랜잭션의 커밋 성공 직후까지다. 자동 매입 완료 재전달·롤백·직원 매입은 집계에서 제외한다. 이 타이머에는 업무 식별자 태그를 달지 않는다. HTTP 지표는 MVC 경로 템플릿과 고정 분류를 사용한다.
- 측정 데이터의 원본은 프로세스 내 타이머와 로컬 Prometheus다. 커밋 직후 프로세스가 종료되는 경우 표본을 잃을 수 있다. 이 지표를 금융 기록과 대조할 때는 DB의 상태를 기준으로 삼는다.

## 검토한 대안

- k6 결과만 사용하면 HTTP 응답 시간은 확인할 수 있으나 응답 이후의 매입 처리 지연과 JVM·DB 풀 상태를 같은 시계열에서 보기 어렵다.
- 로그에서 주문 번호로 접수와 매입을 조인하면 한 건의 흐름은 추적할 수 있으나 식별자 노출 관리와 별도의 로그 저장소가 필요하다.
- OpenTelemetry Collector와 분산 추적은 여러 서비스 구간을 조사하는 데 적합하다. 이번 기준선은 단일 Spring 앱의 집계 지표가 목적이므로 이미 제공되는 Micrometer 지표를 사용한다.

## 영향 범위

Actuator 수집용 HTTP 경로와 로컬 실행 문서를 추가한다. 결제 API·이벤트·DB 스키마에는 기존 계약을 적용한다. 관리 포트 권한은 MariaDB 통합 테스트에서 검사하고, 정상 결제 측정은 전용 Compose 프로젝트에서 재현한다.
