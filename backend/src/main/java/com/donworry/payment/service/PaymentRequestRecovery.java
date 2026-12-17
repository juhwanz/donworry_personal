package com.donworry.payment.service;

import com.donworry.payment.entity.PaymentProcessingStage;
import com.donworry.payment.entity.PaymentStatus;
import com.donworry.payment.repository.PaymentRequestRepository;
import java.sql.SQLRecoverableException;
import java.sql.SQLTransientException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.hibernate.exception.SnapshotIsolationException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.CannotCreateTransactionException;

@Slf4j
@Service
@RequiredArgsConstructor
public class PaymentRequestRecovery {
    static final Duration MAX_AGE = Duration.ofMinutes(10);
    static final Duration ADMISSION_GRACE = Duration.ofSeconds(10);
    static final Duration RETRY_DELAY = Duration.ofSeconds(30);
    static final int MAX_ATTEMPTS = 3;
    private static final int BATCH_SIZE = 16;
    private static final List<PaymentProcessingStage> CANDIDATE_STAGES =
            List.of(PaymentProcessingStage.RECEIVED, PaymentProcessingStage.EVALUATED);

    private final PaymentRequestRepository requests;
    private final PaymentRequestProcessingService processing;
    private final PaymentRequestFlowService flow;

    @Scheduled(fixedDelay = 5000)
    void recover() {
        var now = Instant.now();
        var candidates = requests.findAutoRecoveryCandidates(
                CANDIDATE_STAGES,
                PaymentStatus.PENDING,
                now.minus(MAX_AGE),
                now.minus(ADMISSION_GRACE),
                MAX_ATTEMPTS,
                now,
                PageRequest.of(0, BATCH_SIZE));
        for (var paymentId : candidates) {
            try {
                recover(paymentId);
            } catch (RuntimeException exception) {
                log.warn(
                        "결제 자동 복구 상태 저장 실패 paymentId={} exceptionType={}",
                        paymentId,
                        exception.getClass().getSimpleName());
            }
        }
    }

    void recover(Long paymentId) {
        int attempt = processing.claimAutoRecovery(paymentId);
        if (attempt == 0) return;
        try {
            flow.resume(paymentId);
        } catch (RuntimeException exception) {
            boolean retryable = isRetryable(exception);
            log.warn(
                    "결제 자동 복구 실패 paymentId={} attempt={} retryable={} exceptionType={}",
                    paymentId,
                    attempt,
                    retryable && attempt < MAX_ATTEMPTS,
                    exception.getClass().getSimpleName());
            if (!retryable) processing.stopAutoRecovery(paymentId, attempt);
        }
    }

    private boolean isRetryable(Throwable failure) {
        for (var cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof TransientDataAccessException
                    || cause instanceof RecoverableDataAccessException
                    || cause instanceof CannotCreateTransactionException
                    || cause instanceof SQLTransientException
                    || cause instanceof SQLRecoverableException
                    || cause instanceof SnapshotIsolationException) return true;
        }
        return false;
    }
}
