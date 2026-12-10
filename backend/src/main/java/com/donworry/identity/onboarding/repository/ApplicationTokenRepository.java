package com.donworry.identity.onboarding.repository;

import com.donworry.identity.onboarding.entity.ApplicationToken;
import com.donworry.identity.onboarding.entity.ApplicationTokenPurpose;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

// 토큰은 신청 보관 기간이 끝날 때 deleteForApplication으로만 지운다. 기본 delete 계열은 열지 않는다
public interface ApplicationTokenRepository extends Repository<ApplicationToken, Long> {
    ApplicationToken saveAndFlush(ApplicationToken token);

    Optional<ApplicationToken> findById(Long id);

    List<ApplicationToken> findAll();

    List<ApplicationToken> findAllById(Iterable<Long> ids);

    List<ApplicationToken> findByUserIdAndPurpose(Long userId, ApplicationTokenPurpose purpose);

    @Modifying
    @Query("delete from ApplicationToken t where t.applicationId=:id")
    int deleteForApplication(Long id);

    Optional<ApplicationToken> findByTokenHash(String tokenHash);

    List<ApplicationToken> findByApplicationIdAndPurpose(Long applicationId, ApplicationTokenPurpose purpose);
}
