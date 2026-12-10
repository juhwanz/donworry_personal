package com.donworry.identity.onboarding.repository;

import com.donworry.identity.onboarding.entity.MerchantApplication;
import jakarta.persistence.LockModeType;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

// 신청은 보관 기간이 끝날 때 deleteRetained로만 지운다. 기본 delete 계열은 열지 않는다
// 조건 검색은 JpaSpecificationExecutor를 상속하지 않고 findAll(Specification, Pageable)만 선언한다. 상속하면 delete(Specification)도 열린다.
public interface MerchantApplicationRepository extends Repository<MerchantApplication, Long> {
    Page<MerchantApplication> findAll(Specification<MerchantApplication> spec, Pageable pageable);

    MerchantApplication saveAndFlush(MerchantApplication application);

    Optional<MerchantApplication> findById(Long id);

    boolean existsById(Long id);

    List<MerchantApplication> findAll();

    long count();

    @Query(
            "select a from MerchantApplication a where a.requestedLoginId = :loginId and a.status in (com.donworry.identity.onboarding.entity.ApplicationStatus.EMAIL_VERIFICATION_PENDING, com.donworry.identity.onboarding.entity.ApplicationStatus.REVIEW_PENDING)")
    Optional<MerchantApplication> findReservedLoginId(String loginId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select a from MerchantApplication a where a.applicationId = :id")
    Optional<MerchantApplication> lockById(Long id);

    @Modifying
    @Query("delete from MerchantApplication a where a.applicationId=:id")
    int deleteRetained(Long id);

    @Query("select coalesce(max(a.applicationId),0) from MerchantApplication a")
    long maximumId();

    @Query(
            "select a.applicationId from MerchantApplication a where a.applicationId>:cursor and a.applicationId<=:upper and ((a.status=com.donworry.identity.onboarding.entity.ApplicationStatus.EMAIL_VERIFICATION_PENDING and a.createdAt<=:emailCutoff) or (a.status=com.donworry.identity.onboarding.entity.ApplicationStatus.REJECTED and a.reviewedAt<=:rejectionCutoff)) order by a.applicationId")
    List<Long> retentionCandidates(
            long cursor, long upper, LocalDateTime emailCutoff, LocalDateTime rejectionCutoff, Pageable page);

    // 잠그지 않고 id만 찾는다. 잠금은 lockById로 기본키에 먼저 걸어 이메일 확인과 잠금 순서를 맞춘다 (#335)
    @Query(
            "select a.applicationId from MerchantApplication a where a.email = :email and a.status = com.donworry.identity.onboarding.entity.ApplicationStatus.EMAIL_VERIFICATION_PENDING")
    Optional<Long> findUnverifiedIdByEmail(String email);
}
