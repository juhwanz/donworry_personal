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

## identity에서 쓰는 곳

| 상속 | Repository |
| --- | --- |
| `Repository` | `StaffAccessEvent` · `AdminChangeHistory` · `MerchantKeyHistory` · `OperatorAccessDenial` · `StaffAccountLock` · `MerchantIntegration` · `Merchant` |
| `JpaRepository` | `PlatformUser` · `UserPermission` · `LoginHistory` · `ApplicationToken` · `ApplicationMailDelivery` · `MerchantApplication` |

## 남은 점

- 정해진 규칙은 아니다. [Modulith 03](../modulith/03-module-structure.md)의 `repository/` 설명은 `JpaRepository`라고만 적혀 있고, "기록 테이블은 `Repository`로 좁힌다"는 합의 문서는 없다. 파일을 만든 사람이 그때그때 판단했다
- `JpaRepository` 쪽 6개는 모두 정책상 지우는 경우가 있다. 예를 들어 로그인 기록은 1년 보관 뒤 삭제한다 ([#147 설계](../identity/147-login-history-design.md)). 그래서 "삭제 금지 기록인데 잘못 열려 있다"는 아니다
- 다만 실제로 쓰는 삭제는 `deleteExpiredBatch`처럼 직접 만든 쿼리 하나뿐인데, `delete()` · `deleteAll()`까지 함께 열려 있다. `Repository`로 좁히면 "정해진 방법으로만 지운다"까지 타입으로 막을 수 있다
- 규칙으로 정할지, 기존 Repository를 맞출지는 아직 정하지 않았다

## 헷갈리기 쉬운 점

- "구현이 없다"가 아니다. 구현은 그대로 있고 **선언이 없을 뿐**이다
- 전부 막는 것이 아니라 **필요한 것만 골라 연다.** `save`가 필요하면 직접 선언한다
- 컴파일 단계에서 막는 것이다. 네이티브 쿼리나 DB 권한까지 막지는 않는다
