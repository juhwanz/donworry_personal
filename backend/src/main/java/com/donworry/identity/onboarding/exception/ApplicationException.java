package com.donworry.identity.onboarding.exception;

import lombok.*;

@Getter
@RequiredArgsConstructor
public class ApplicationException extends RuntimeException {
    private final ApplicationErrorCode errorCode;
}
