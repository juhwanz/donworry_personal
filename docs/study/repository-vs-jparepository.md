# Repository와 JpaRepository

> 기준 커밋: `dev` `3bf46002` (2026-12-09)

## 한 줄 요약

지우면 안 되는 기록 테이블은 `JpaRepository` 대신 빈 `Repository`를 상속하고, 필요한 메서드만 직접 선언한다. 그러면 삭제하는 코드는 컴파일되지 않는다.

## 상속 관계

```
Repository                 ← 메서드 선언이 하나도 없는 표시용 인터페이스
 └ CrudRepository          ← save, findById, delete, deleteAll …
    └ ListCrudRepository / PagingAndSortingRepository
       └ JpaRepository     ← flush, saveAllAndFlush, deleteAllInBatch …
```

둘 다 Spring Data JPA를 쓴다. 어느 쪽을 상속하든 실행할 때 붙는 구현체는 같은 `SimpleJpaRepository`이고, 그 안에는 `delete`도 구현되어 있다.

차이는 **인터페이스에 선언된 메서드만 우리 코드에서 부를 수 있다**는 점이다.

- `JpaRepository`를 상속하면 `delete()` · `deleteAll()` · `deleteAllInBatch()`까지 자동으로 선언된다
- `Repository`를 상속하면 아무것도 선언되지 않는다. 필요한 메서드를 직접 한 줄씩 적으면 Spring이 기존 구현이나 쿼리 메서드로 연결해 준다

## 왜 이렇게 했나

[AGENTS.md 4절](../../AGENTS.md#4-backend-규칙)은 "참조되는 금융 · 조사 기록은 물리 삭제하지 않는다"고 정한다.
이 규칙을 문서와 리뷰에만 맡기지 않고 **타입으로 막은 것**이다. 누가 실수로 기록을 지우는 코드를 써도 컴파일 에러가 난다.

```java
// 접근 기록은 쌓기만 한다. 삭제 · 수정 메서드를 열지 않는다
public interface StaffAccessEventRepository extends Repository<StaffAccessEvent, Long> {
    StaffAccessEvent saveAndFlush(StaffAccessEvent event);   // 직접 선언 → 쓸 수 있음

    List<StaffAccessEvent> findByStaffIdAndOccurredAtBetweenOrderByOccurredAtAscEventIdAsc(
            Long staffId, LocalDateTime from, LocalDateTime to);
    // delete는 선언하지 않음 → 호출하면 컴파일 에러
}
```

([StaffAccessEventRepository.java](../../backend/src/main/java/com/donworry/identity/repository/StaffAccessEventRepository.java))

삭제는 막고 필요한 변경만 좁게 여는 예도 있다. 사장님 403 기록은 행을 지우지 않고, 보관 기간이 지난 IP만 비우는 쿼리 하나만 연다.

```java
// 조사 원본 행은 삭제하지 않고, 보관 기간이 지난 IP만 비운다.
public interface OperatorAccessDenialRepository extends Repository<OperatorAccessDenial, Long> {
    OperatorAccessDenial saveAndFlush(OperatorAccessDenial denial);

    @Modifying
    @Query(value = "UPDATE operator_access_denials SET client_ip = NULL WHERE ...", nativeQuery = true)
    int clearExpiredIpsBatch(String cutoff);
}
```

([OperatorAccessDenialRepository.java](../../backend/src/main/java/com/donworry/identity/repository/OperatorAccessDenialRepository.java))

## identity에 적용한 결과

처음에는 7개만 `Repository`였고, 6개는 `JpaRepository`였다. 그 6개는 모두 정책상 지우는 경우가 있다. 예를 들어 로그인 기록은 1년 보관 뒤 삭제한다 ([#147 설계](../identity/147-login-history-design.md)). 그래서 "삭제 금지 기록인데 잘못 열려 있다"는 아니었다.

다만 실제로 쓰는 삭제는 `deleteExpiredBatch`처럼 정해진 대상만 지우는 쿼리뿐인데, `delete()` · `deleteAll()`까지 함께 열려 있었다. 그래서 5개를 `Repository`로 좁혀 "정해진 방법으로만 지운다"까지 타입으로 막았다.

| Repository | 열어 둔 삭제 |
| --- | --- |
| `LoginHistory` | `deleteExpiredBatch` — 보관 기간 지난 행 |
| `ApplicationToken` · `ApplicationMailDelivery` | `deleteForApplication` — 보관 기간 끝난 신청의 행 |
| `MerchantApplication` | `deleteRetained` — 보관 기간 끝난 신청 |
| `UserPermission` | `deleteByUserId` — 계정 권한을 통째로 바꿀 때 |

`PlatformUser`는 계정 테이블이고 조회 메서드를 여러 곳에서 써서 이번에는 그대로 두었다.

좁히다가 컴파일 에러가 한 번 났다. `ApplicationMailQueryService`가 `tokens.findAllById(...)`를 여러 줄에 걸쳐 부르고 있어서 검색으로는 못 찾았고, 컴파일러가 찾아 줬다. 쓰는 메서드를 빠뜨리면 실행 전에 바로 드러난다는 것도 이 방식의 장점이다.

### 옆문: JpaSpecificationExecutor

`MerchantRepository` · `MerchantApplicationRepository`는 관리자 목록 검색 때문에 `JpaSpecificationExecutor`도 상속하고 있었다. 그런데 이 인터페이스 안에 조건으로 지우는 `delete(...)`가 들어 있다 (spring-data-jpa 4.2.0 jar에서 확인). `Repository`로 좁혀도 이쪽으로 삭제가 열려 있었다.

실제로 쓰는 것은 `findAll(Specification, Pageable)` 하나뿐이라, 상속을 빼고 그 메서드만 선언했다. `save`를 선언하면 Spring이 기본 구현에 연결해 주듯 이것도 연결된다. 관리자 가맹점 검색(`AdminMerchantHttpTests`)과 신청 목록 검색(`ApplicationApprovalHttpTests`)을 실제 DB로 돌려 확인했다.

```java
public interface MerchantRepository extends Repository<Merchant, Long> {
    Page<Merchant> findAll(Specification<Merchant> spec, Pageable pageable);  // 검색만 연다
```

## 규칙

이 작업 뒤 [AGENTS.md 4절](../../AGENTS.md#4-backend-규칙)에 규칙으로 넣었다. 적용 범위는 `identity` 모듈만이다 (`PlatformUserRepository` 제외). 다른 모듈의 `JpaRepository`는 아직 바꾸지 않았다.

## 헷갈리기 쉬운 점

- "구현이 없다"가 아니다. 구현은 그대로 있고 **선언이 없을 뿐**이다
- 전부 막는 것이 아니라 **필요한 것만 골라 연다.** `save`가 필요하면 직접 선언한다
- 컴파일 단계에서 막는 것이다. 네이티브 쿼리나 DB 권한까지 막지는 않는다
- `extends Repository<T, ID>`(인터페이스, `org.springframework.data.repository`)와 `@Repository`(어노테이션, `org.springframework.stereotype`)는 이름만 같고 다른 것이다
  - 인터페이스: Spring Data가 구현체를 만들어 준다. Entity가 필요하다
  - 어노테이션: "DB 접근 계층" 표시. Bean으로 등록하고 DB 예외를 Spring 예외로 바꿔 준다
  - 예: [ApplicationRateLimitRepository](../../backend/src/main/java/com/donworry/identity/onboarding/repository/ApplicationRateLimitRepository.java)는 Entity 없이 `JdbcTemplate`으로 SQL을 직접 쓰는 `@Repository` 클래스다. `INSERT ... ON DUPLICATE KEY UPDATE`로 행을 만들고 `SELECT ... FOR UPDATE`로 잠가서, 동시에 온 요청도 한 줄을 잠근 뒤 횟수를 센다. 직접 만든 메서드만 있어 이 규칙의 대상이 아니다
