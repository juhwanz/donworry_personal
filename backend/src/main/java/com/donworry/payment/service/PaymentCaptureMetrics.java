package com.donworry.payment.service;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.time.Instant;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Component
@Profile("load-test-monitoring & !prod")
class PaymentCaptureMetrics {
    static final String METRIC_NAME = "donworry.payment.capture.duration";

    private final Timer timer;

    PaymentCaptureMetrics(MeterRegistry registry) {
        timer = Timer.builder(METRIC_NAME)
                .description("Time from persisted payment admission to committed automatic capture")
                .publishPercentileHistogram()
                .minimumExpectedValue(Duration.ofMillis(1))
                .maximumExpectedValue(Duration.ofMinutes(1))
                .register(registry);
    }

    void recordAfterCommit(Instant admittedAt) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                var duration = Duration.between(admittedAt, Instant.now());
                if (!duration.isNegative()) {
                    timer.record(duration);
                }
            }
        });
    }
}
