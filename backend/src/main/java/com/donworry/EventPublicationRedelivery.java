package com.donworry;

import com.donworry.fds.api.FdsEvaluationFailureAnalyzed;
import com.donworry.settlement.api.PaymentRefundSucceeded;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tag;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.SmartLifecycle;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.modulith.events.EventPublication.Status;
import org.springframework.modulith.events.IncompleteEventPublications;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Slf4j
@Component
public class EventPublicationRedelivery implements SmartLifecycle {

    private static final int BATCH_SIZE = 16;
    private static final Duration STARTUP_WAIT = Duration.ofSeconds(10);

    private final NamedParameterJdbcTemplate jdbc;
    private final IncompleteEventPublications publications;
    private final Instant startedAt = Instant.now();
    private final Map<String, Policy> inFlight = new HashMap<>();
    private final Policy general;
    private final Policy refund;
    private final Policy insiderReport;
    private final boolean refundEnabled;
    private final String insiderReportEventType;
    private boolean startupComplete;
    private volatile boolean running;

    EventPublicationRedelivery(
            NamedParameterJdbcTemplate jdbc,
            IncompleteEventPublications publications,
            MeterRegistry meters,
            @Value("${donworry.event-redelivery.max-retries:3}") int maxRetries,
            @Value("${payment.refund-completion.enabled:false}") boolean refundEnabled,
            @Value("${payment.refund-completion.redelivery-max-attempts:10}") int refundMaxAttempts,
            @Value("${donworry.insider-report.redelivery-max-retries:3}") int reportMaxRetries,
            @Value("${donworry.insider-report.redelivery-event-type}") String insiderReportEventType) {
        this.jdbc = jdbc;
        this.publications = publications;
        this.refundEnabled = refundEnabled;
        this.insiderReportEventType = insiderReportEventType;
        this.general = new Policy(meters, "general", attemptsWithInitial(maxRetries));
        this.refund = new Policy(meters, "refund", refundMaxAttempts);
        this.insiderReport = new Policy(meters, "insider_report", attemptsWithInitial(reportMaxRetries));
    }

    @Override
    public int getPhase() {
        return WebServerApplicationContext.START_STOP_LIFECYCLE_PHASE - 1;
    }

    @Override
    public synchronized void start() {
        if (!startupComplete) {
            try {
                recoverPreviousPublications();
                startupComplete = true;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("이전 프로세스의 이벤트 복구가 중단됐습니다", e);
            }
        }
        running = true;
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public synchronized void stop() {
        running = false;
    }

    @Override
    public boolean isPauseable() {
        return false;
    }

    synchronized void recoverPreviousPublications() throws InterruptedException {
        // The previous process is gone. New deliveries have publication dates at or after this startup boundary.
        int recovered = jdbc.update("""
                UPDATE EVENT_PUBLICATION
                SET STATUS = 'FAILED', COMPLETION_ATTEMPTS = COALESCE(COMPLETION_ATTEMPTS, 0)
                WHERE COMPLETION_DATE IS NULL AND PUBLICATION_DATE < :startedAt
                  AND (STATUS IS NULL OR STATUS IN ('PUBLISHED', 'PROCESSING', 'RESUBMITTED')
                       OR (STATUS = 'FAILED' AND COMPLETION_ATTEMPTS IS NULL))
                """, Map.of("startedAt", Timestamp.from(startedAt)));
        log.info("이전 프로세스의 미완료 이벤트 복구 건수={}", recovered);
        long deadline = System.nanoTime() + STARTUP_WAIT.toNanos();
        var firstPass = new RetryPass(startedAt, null, deadline);
        var secondPass = new RetryPass(startedAt, startedAt, deadline);
        for (var policy : List.of(general, refund, insiderReport)) retry(policy, firstPass);
        // Retry transient conflicts after the first pass has given related listeners time to settle.
        for (var policy : List.of(general, refund, insiderReport)) retry(policy, secondPass);
    }

    @Scheduled(
            initialDelayString = "${donworry.event-redelivery.delay:PT5M}",
            fixedDelayString = "${donworry.event-redelivery.delay:PT5M}")
    public synchronized void retryGeneral() throws InterruptedException {
        retry(general, new RetryPass(Instant.now(), null, 0));
    }

    @Scheduled(
            initialDelayString = "${payment.refund-completion.redelivery-delay:PT5M}",
            fixedDelayString = "${payment.refund-completion.redelivery-delay:PT5M}")
    public synchronized void retryRefund() throws InterruptedException {
        retry(refund, new RetryPass(Instant.now(), null, 0));
    }

    @Scheduled(
            initialDelayString = "${donworry.insider-report.redelivery-delay:PT5M}",
            fixedDelayString = "${donworry.insider-report.redelivery-delay:PT5M}")
    public synchronized void retryInsiderReport() throws InterruptedException {
        retry(insiderReport, new RetryPass(Instant.now(), null, 0));
    }

    private void retry(Policy policy, RetryPass pass) throws InterruptedException {
        if (pass.deadline() == 0 && !running) return;
        if (policy == refund && !refundEnabled) return;
        collectOutcomes();

        List<FailedPublication> failed =
                jdbc.query("""
                SELECT ID, EVENT_TYPE, COMPLETION_ATTEMPTS, LAST_RESUBMISSION_DATE FROM EVENT_PUBLICATION
                WHERE STATUS = 'FAILED' AND COMPLETION_DATE IS NULL AND PUBLICATION_DATE < :before
                ORDER BY PUBLICATION_DATE, ID
                """, Map.of("before", Timestamp.from(pass.publishedBefore())), (row, index) -> {
                    var resubmitted = row.getTimestamp(4);
                    return new FailedPublication(
                            row.getString(1),
                            row.getString(2),
                            row.getInt(3),
                            resubmitted == null ? null : resubmitted.toInstant());
                });
        var matching = failed.stream()
                .filter(row -> policyFor(row.eventType()) == policy)
                .toList();
        var withinLimit = matching.stream()
                .filter(row -> row.attempts() < policy.maxAttempts)
                .toList();
        policy.recordExhausted(matching.size() - withinLimit.size());
        var eligible = pass.resubmittedAfter() == null
                ? withinLimit
                : withinLimit.stream()
                        .filter(row -> row.resubmittedAt() != null
                                && !row.resubmittedAt().isBefore(pass.resubmittedAfter()))
                        .toList();
        int start = 0;
        while (start < eligible.size()) {
            int end = Math.min(start + BATCH_SIZE - inFlight.size(), eligible.size());
            if (end == start || pass.hasExpired()) {
                log.warn("이벤트 재전송 잔여 정책={} 미요청={} 처리중={}", policy.name, eligible.size() - start, inFlight.size());
                return;
            }
            dispatch(policy, eligible.subList(start, end));
            if (pass.deadline() == 0) return;
            while (!inFlight.isEmpty() && !pass.hasExpired()) {
                Thread.sleep(25);
                collectOutcomes();
            }
            if (pass.hasExpired()) {
                log.warn("기동 이벤트 복구 대기 시간 도달 정책={} 미요청={} 처리중={}", policy.name, eligible.size() - end, inFlight.size());
                return;
            }
            start = end;
        }
    }

    private void dispatch(Policy policy, List<FailedPublication> batch) {
        var ids = batch.stream().map(FailedPublication::id).collect(Collectors.toSet());
        publications.resubmitIncompletePublications(publication -> publication.getStatus() == Status.FAILED
                && !publication.isCompleted()
                && publication.getCompletionAttempts() < policy.maxAttempts
                && ids.contains(publication.getIdentifier().toString()));

        var result = outcomes(ids);
        int sent = 0;
        for (var row : batch) {
            var outcome = result.get(row.id());
            if (outcome != null && outcome.attempts() > row.attempts()) {
                inFlight.put(row.id(), policy);
                sent++;
            }
        }
        policy.submitted.increment(sent);
        log.info("이벤트 재전송 정책={} 요청={}", policy.name, sent);
        collectOutcomes();
    }

    private void collectOutcomes() {
        if (inFlight.isEmpty()) return;
        var result = outcomes(inFlight.keySet());
        var completed = new HashMap<Policy, Integer>();
        inFlight.entrySet().removeIf(entry -> {
            var outcome = result.get(entry.getKey());
            if (outcome == null) return true;
            if (outcome.completed()) completed.merge(entry.getValue(), 1, Integer::sum);
            return outcome.settled();
        });
        completed.forEach((policy, count) -> {
            policy.completed.increment(count);
            log.info("이벤트 재전송 완료 정책={} 완료={}", policy.name, count);
        });
    }

    private Map<String, Outcome> outcomes(Set<String> ids) {
        return jdbc
                .query(
                        """
                        SELECT ID, COMPLETION_ATTEMPTS, COMPLETION_DATE IS NOT NULL AS DONE, STATUS
                        FROM EVENT_PUBLICATION WHERE ID IN (:ids)
                        """,
                        Map.of("ids", ids),
                        (row, index) ->
                                new Outcome(row.getString(1), row.getInt(2), row.getBoolean(3), row.getString(4)))
                .stream()
                .collect(Collectors.toMap(Outcome::id, outcome -> outcome));
    }

    private Policy policyFor(String eventType) {
        if (eventType.equals(FdsEvaluationFailureAnalyzed.class.getName())) return null;
        if (eventType.equals(PaymentRefundSucceeded.class.getName())) return refund;
        if (eventType.equals(insiderReportEventType)) return insiderReport;
        return general;
    }

    private static int attemptsWithInitial(int retries) {
        if (retries < 1) throw new IllegalArgumentException("이벤트 재시도 상한은 1 이상이어야 합니다");
        return Math.addExact(retries, 1);
    }

    private record RetryPass(Instant publishedBefore, Instant resubmittedAfter, long deadline) {
        boolean hasExpired() {
            return deadline != 0 && System.nanoTime() >= deadline;
        }
    }

    private record FailedPublication(String id, String eventType, int attempts, Instant resubmittedAt) {}

    private record Outcome(String id, int attempts, boolean completed, String status) {
        boolean settled() {
            return completed || "FAILED".equals(status);
        }
    }

    private static class Policy {
        private final Counter submitted;
        private final Counter completed;
        private final String name;
        private final int maxAttempts;
        private final AtomicInteger exhausted;

        Policy(MeterRegistry meters, String name, int maxAttempts) {
            if (maxAttempts < 1) throw new IllegalArgumentException("이벤트 시도 상한은 1 이상이어야 합니다");
            this.submitted = meters.counter("donworry.event.redelivery.submitted", "policy", name);
            this.completed = meters.counter("donworry.event.redelivery.completed", "policy", name);
            this.name = name;
            this.maxAttempts = maxAttempts;
            this.exhausted = meters.gauge(
                    "donworry.event.redelivery.exhausted", List.of(Tag.of("policy", name)), new AtomicInteger());
        }

        void recordExhausted(int count) {
            if (exhausted.getAndSet(count) != count && count > 0) {
                log.error("이벤트 재시도 상한 도달 정책={} 건수={} 최대시도={}", name, count, maxAttempts);
            }
        }
    }
}
