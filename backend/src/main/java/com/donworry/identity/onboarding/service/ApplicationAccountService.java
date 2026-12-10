package com.donworry.identity.onboarding.service;

import com.donworry.identity.onboarding.entity.ApplicationTokenPurpose;
import com.donworry.identity.onboarding.repository.ApplicationTokenRepository;
import com.donworry.identity.onboarding.repository.MerchantApplicationRepository;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class ApplicationAccountService {
    private final MerchantApplicationRepository applications;
    private final ApplicationTokenRepository tokens;

    public boolean isLoginIdReservedByAnotherApplication(String loginId, Long applicationId) {
        return applications
                .findReservedLoginId(loginId)
                .filter(application -> !application.getApplicationId().equals(applicationId))
                .isPresent();
    }

    @Transactional
    public void revokeInitialPasswordTokens(Long userId) {
        tokens.findByUserIdAndPurpose(userId, ApplicationTokenPurpose.INITIAL_PASSWORD_SETUP)
                .forEach(token -> token.revoke(LocalDateTime.now(ZoneOffset.UTC)));
    }
}
