# JPA 대신 JdbcTemplate으로 짠 Repository

> 기준 커밋: `feature/study-notes` `222e971f` (2026-12-09)

## 한 줄 요약

identity에는 Entity 없이 `JdbcTemplate`으로 SQL을 직접 쓰는 `@Repository` 클래스가 2개 있다. JPA로는 원하는 동작을 만들기 어렵거나, 만들면 보안 값이 로그에 새기 때문이다.

## 두 클래스

| 클래스 | 하는 일 | JPA를 안 쓴 이유 | 근거 |
| --- | --- | --- | --- |
| [MerchantRequestNonceRepository](../../backend/src/main/java/com/donworry/identity/repository/MerchantRequestNonceRepository.java) | CakeShop 요청의 nonce를 한 번만 쓰게 기록 (재전송 공격 방지) | 중복 INSERT를 오류로 거절하면 MariaDB 드라이버가 **nonce 값을 로그에 남긴다** | [#219 설계](../identity/219-merchant-hmac.md)에 재현 기록 |
| [ApplicationRateLimitRepository](../../backend/src/main/java/com/donworry/identity/onboarding/repository/ApplicationRateLimitRepository.java) | 이용 신청 · 메일 재발송 횟수 제한 | 같은 대상의 첫 요청이 동시에 와도 **한 줄만 만들고 잠근 뒤 센다** | 문서에는 없음. 아래 실험으로 동작만 확인 |

## nonce: 오류 없이 거절하기

nonce 중복은 공격이 아니어도 재시도로 자주 생기는 **정상 거절**이다. JPA `save()`로 INSERT하면 중복일 때 UNIQUE 오류가 나고, 그 오류 메시지에 nonce 값이 찍혀 로그로 나간다.

그래서 순서를 직접 정했다.

1. 가맹점 행을 `SELECT ... FOR UPDATE`로 잠근다
2. 같은 nonce가 있는지 먼저 조회한다
3. 없을 때만 INSERT한다

UNIQUE 제약은 마지막 방어선으로만 남긴다.

## rate limit: 동시에 와도 한 줄만

JPA로 짜면 보통 이렇게 된다.

```java
var row = repo.findByScopeAndSubjectHash(...)           // 없음
        .orElseGet(() -> repo.save(new RateLimit(...)));  // 만들기
```

같은 IP의 첫 요청 두 개가 동시에 오면 둘 다 "없음"을 보고 둘 다 INSERT한다. 하나는 UNIQUE 오류로 터진다. JPA에는 "없으면 만들고 있으면 그대로"(upsert)가 없다.

`ApplicationRateLimitRepository.lock()`은 SQL 두 문장으로 해결한다.

```sql
INSERT ... ON DUPLICATE KEY UPDATE rate_limit_id = rate_limit_id  -- 없으면 만들고, 있으면 그대로
SELECT attempt_times ... FOR UPDATE                                -- 그 행을 잠그고 읽기
```

JPA에서도 `@Query(nativeQuery = true)`로 같은 SQL을 쓸 수는 있다. 하지만 그러면 쿼리 대부분이 네이티브 SQL이 되고, 문자열 하나(`attempt_times`)를 읽고 쓰는 데 Entity를 둘 이유가 적다. (이 판단은 추정이다. 만든 당시 기록이 없다)

## 실험: 정말 동시에 와도 맞게 세나

`ApplicationRateLimitMariaDbTests`: 같은 IP로 첫 신청 10개를 동시에 보낸다.

| 조건 | 통과한 요청 | 생긴 행 | 테스트 |
| --- | --- | --- | --- |
| 지금 코드 | 5 | 1 | 통과 |
| `FOR UPDATE`만 뺌 | 5 | 1 | **통과** |
| 트랜잭션을 없앰 (`NOT_SUPPORTED`) | 10 | 1 | 실패 |

- 트랜잭션을 없애면 10개가 다 통과한다. 이 테스트가 동시성 문제를 실제로 잡아낸다는 뜻이다
- `FOR UPDATE`를 빼도 통과했다. `INSERT ... ON DUPLICATE KEY UPDATE`가 이미 그 행에 배타 잠금을 걸고 트랜잭션 끝까지 들고 있어서, 다음 요청이 그 줄에서 기다리기 때문이다. 그래서 지금의 `FOR UPDATE`는 "이 행을 잠그고 읽는다"는 의도를 드러내는 이중 안전장치다
  - [MySQL 8.4 문서 17.7.3](https://dev.mysql.com/doc/refman/8.4/en/innodb-locks-set.html): "INSERT ... ON DUPLICATE KEY UPDATE differs from a simple INSERT in that an exclusive lock rather than a shared lock is placed on the row to be updated when a duplicate-key error occurs." "All InnoDB locks held by a transaction are released when the transaction is committed or aborted."
  - 첫 요청이 행을 새로 만드는 경우도 같다. 같은 문서: "INSERT sets an exclusive lock on the inserted row."
  - [MariaDB InnoDB Lock Modes](https://mariadb.com/kb/en/innodb-lock-modes/)는 이 문장을 직접 다루지 않는다. "Duplicate-key checking on a unique index is the exception, taking a next-key lock at every isolation level."만 있다. 그래서 근거는 MySQL 문서(같은 InnoDB 엔진)와 위 실험 결과다
- 실험용 변경은 모두 되돌렸고, 테스트만 남겼다

## 헷갈리기 쉬운 점

- `@Repository`(어노테이션)와 `extends Repository<T, ID>`(Spring Data 인터페이스)는 다르다 → [Repository와 JpaRepository](repository-vs-jparepository.md)
- MyBatis로도 짤 수 있지만, 고정 SQL 몇 개뿐이라 새 기술(ADR 필요)을 들일 이유가 약하다. 이미 있는 `JdbcTemplate`으로 충분하다
- 테스트가 통과했다고 그 테스트가 의미 있는 것은 아니다. **일부러 깨뜨렸을 때 실패하는지**까지 봐야 한다
