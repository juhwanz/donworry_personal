package com.donworry.payment.service;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

import com.donworry.MariaDbTestContainerConfig;
import com.donworry.payment.entity.*;
import com.donworry.payment.repository.*;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;

@Tag("mariadb")
@SpringBootTest
@Import(MariaDbTestContainerConfig.class)
class PaymentRequestRealFlowMariaDbTests {
    @Autowired
    PaymentRequestFlowService flow;

    @Autowired
    PaymentRequestAdmissionService admission;

    @Autowired
    PaymentRequestProcessingService processing;

    @Autowired
    PaymentEvaluationService evaluation;

    @Autowired
    PaymentRequestRecovery recovery;

    @Autowired
    PaymentRepository payments;

    @Autowired
    PaymentRequestRepository requests;

    @Autowired
    JdbcTemplate jdbc;

    private PaymentRequestCommand command() {
        return command(UUID.randomUUID().toString(), signals("KR"));
    }

    private PaymentRequestCommand command(String customerRef, PaymentRiskSignals signals) {
        return new PaymentRequestCommand(
                2L,
                UUID.randomUUID().toString(),
                customerRef,
                1000L,
                Instant.now().minusSeconds(1),
                UUID.randomUUID(),
                signals);
    }

    private PaymentRiskSignals signals(String country) {
        var id = UUID.randomUUID().toString();
        return PaymentRiskSignals.builder()
                .deviceId("device-" + id)
                .cardToken("card-" + id)
                .cardDisplayLabel("신한 **** 1234")
                .ipCountryCode(country == null ? "KR" : country)
                .ipAddress("203.0.113.10")
                .buyerEmail("Buyer-" + id + "@Example.com")
                .build();
    }

    private PaymentStatus settled(long id) {
        await().atMost(Duration.ofSeconds(10))
                .until(
                        () -> payments.findById(id).orElseThrow().getStatus(),
                        status -> status != PaymentStatus.PENDING);
        return payments.findById(id).orElseThrow().getStatus();
    }

    private void completed(long id) {
        await().atMost(Duration.ofSeconds(10))
                .untilAsserted(
                        () -> assertThat(payments.findById(id).orElseThrow().getStatus())
                                .isEqualTo(PaymentStatus.CAPTURED));
        assertThat(requests.findByPaymentId(id).orElseThrow().getProcessingStage())
                .isEqualTo(PaymentProcessingStage.AUTHORIZED);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fds_evaluations WHERE payment_id=?", Long.class, id))
                .isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT merchant_id FROM fds_evaluations WHERE payment_id=?", Long.class, id))
                .isEqualTo(payments.findById(id).orElseThrow().getMerchantId());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM captures WHERE payment_id=?", Long.class, id))
                .isEqualTo(1);
    }

    private long recoverablePayment(PaymentRequestCommand command) {
        long id = admission.admit(command).paymentId();
        jdbc.update(
                "UPDATE payment_requests SET created_at = UTC_TIMESTAMP(6) - INTERVAL 20 SECOND WHERE payment_id=?",
                id);
        return id;
    }

    private void assertRecoveryCompleted(long id) {
        completed(id);
        assertThat(payments.findById(id).orElseThrow().getAuthorizationRef()).isNotBlank();
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM settlements s JOIN captures c ON c.capture_id = s.capture_id
                WHERE c.payment_id = ? AND s.status = 'SCHEDULED'
                """, Long.class, id)).isEqualTo(1);
    }

    // RECEIVED에서 중단됐어도 이미 P2에 저장된 최초 UUID 평가를 이어서 쓴다.
    @Test
    void recover_afterFdsCommittedBeforePaymentSnapshot_reusesOriginalEvaluation() {
        long id = recoverablePayment(command());
        var input = processing.evaluationInput(id).orElseThrow();
        var original = evaluation.evaluateObserved(input).evaluation();

        recovery.recover(id);
        recovery.recover(id);

        assertRecoveryCompleted(id);
        var stored = requests.findByPaymentId(id).orElseThrow();
        assertThat(stored.getEvaluationRequestId()).isEqualTo(original.evaluationRequestId());
        assertThat(stored.getEvaluationId()).isEqualTo(original.evaluationId());
        assertThat(stored.getAutoRecoveryAttempts()).isEqualTo(1);
    }

    // EVALUATED에서 중단되면 저장된 평가로 승인부터 이어가고 다시 평가하지 않는다.
    @Test
    void recover_afterPaymentSnapshot_commitsAuthorizationAndCaptureOnce() {
        long id = recoverablePayment(command());
        var observed =
                evaluation.evaluateObserved(processing.evaluationInput(id).orElseThrow());
        processing.saveEvaluation(id, observed);

        recovery.recover(id);
        recovery.recover(id);

        assertRecoveryCompleted(id);
        assertThat(requests.findByPaymentId(id).orElseThrow().getEvaluationId())
                .isEqualTo(observed.evaluation().evaluationId());
    }

    // 자동 재개와 같은 키 POST가 겹쳐도 기존 ID의 금융 기록이 한 건씩 남는다.
    @Test
    void recover_whenConcurrentWithSameKeyPost_preservesOriginalPayment() throws Exception {
        var command = command();
        long id = recoverablePayment(command);
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var automatic = pool.submit(() -> {
                start.await();
                recovery.recover(id);
                return null;
            });
            var sameKey = pool.submit(() -> {
                start.await();
                return flow.submit(command);
            });
            start.countDown();
            assertThat(sameKey.get(20, TimeUnit.SECONDS).paymentId()).isEqualTo(id);
            automatic.get(20, TimeUnit.SECONDS);
        }
        assertRecoveryCompleted(id);
    }

    // 횟수는 처리 전에 커밋되고, 대기 시간과 상한은 뒤따르는 실행에서도 적용된다.
    @Test
    void claimAutoRecovery_whenAttemptWasInterrupted_retainsCooldownAndLimit() {
        long id = recoverablePayment(command());
        assertThat(processing.claimAutoRecovery(id)).isEqualTo(1);
        assertThat(processing.claimAutoRecovery(id)).isZero();
        assertThat(requests.findByPaymentId(id).orElseThrow().getAutoRecoveryAttempts())
                .isEqualTo(1);
        for (int attempt = 2; attempt <= 3; attempt++) {
            jdbc.update("""
                    UPDATE payment_requests SET auto_recovery_next_attempt_at = UTC_TIMESTAMP(6)
                    WHERE payment_id = ?
                    """, id);
            assertThat(processing.claimAutoRecovery(id)).isEqualTo(attempt);
        }
        jdbc.update(
                "UPDATE payment_requests SET auto_recovery_next_attempt_at = UTC_TIMESTAMP(6) WHERE payment_id=?", id);
        recovery.recover(id);
        assertThat(requests.findByPaymentId(id).orElseThrow().getAutoRecoveryAttempts())
                .isEqualTo(3);
        assertThat(payments.findById(id).orElseThrow().getStatus()).isEqualTo(PaymentStatus.PENDING);
    }

    // 복구 후보 조회에서 오래되거나 직원 검토가 필요한 접수를 건너뛴다.
    @Test
    void recover_whenExpiredOrNeedsReview_preservesExistingStage() {
        long expired = recoverablePayment(command());
        jdbc.update(
                "UPDATE payment_requests SET created_at = UTC_TIMESTAMP(6) - INTERVAL 11 MINUTE WHERE payment_id=?",
                expired);
        long review = recoverablePayment(command());
        jdbc.update("""
                UPDATE payment_requests SET processing_stage = 'NEEDS_REVIEW', evaluation_id = 1,
                    evaluation_result = 'ERROR', evaluation_error_code = 'TEST', evaluated_at = UTC_TIMESTAMP(6)
                WHERE payment_id = ?
                """, review);
        long eligible = recoverablePayment(command());
        var now = Instant.now();
        var candidates = requests.findAutoRecoveryCandidates(
                List.of(PaymentProcessingStage.RECEIVED, PaymentProcessingStage.EVALUATED),
                PaymentStatus.PENDING,
                now.minus(PaymentRequestRecovery.MAX_AGE),
                now.minus(PaymentRequestRecovery.ADMISSION_GRACE),
                PaymentRequestRecovery.MAX_ATTEMPTS,
                now,
                PageRequest.of(0, 1000));
        assertThat(candidates).contains(eligible).doesNotContain(expired, review);

        for (long excluded : new long[] {expired, review}) {
            recovery.recover(excluded);
            assertThat(requests.findByPaymentId(excluded).orElseThrow().getAutoRecoveryAttempts())
                    .isZero();
            assertThat(payments.findById(excluded).orElseThrow().getStatus()).isEqualTo(PaymentStatus.PENDING);
        }
        recovery.recover(eligible);
        assertRecoveryCompleted(eligible);
    }

    // P2 커밋 이후 P5 저장 전에 중단돼도 실제 P2의 같은 UUID 응답을 복원한다.
    @Test
    void submit_afterRealP2Commit_restoresEvaluationAndCapturesOnce() {
        var c = command();
        var accepted = admission.admit(c);
        var input = processing.evaluationInput(accepted.paymentId()).orElseThrow();
        var original = evaluation
                .evaluateAndDecide(PaymentRules.State.pending(), input)
                .evaluation();
        flow.submit(c);
        flow.submit(c);
        completed(accepted.paymentId());
        assertThat(requests.findByPaymentId(accepted.paymentId()).orElseThrow().getEvaluationId())
                .isEqualTo(original.evaluationId());
    }

    // 실제 P2·모의 승인·P6 흐름에서도 같은 요청의 동시 실행이 한 결제로 수렴한다.
    @Test
    void submit_whenConcurrentWithRealP2_createsOneEvaluationAndCapture() throws Exception {
        var c = command();
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(() -> {
                start.await();
                return flow.submit(c);
            });
            var b = pool.submit(() -> {
                start.await();
                return flow.submit(c);
            });
            start.countDown();
            var first = a.get(20, TimeUnit.SECONDS);
            assertThat(b.get(20, TimeUnit.SECONDS).paymentId()).isEqualTo(first.paymentId());
            completed(first.paymentId());
        }
    }

    // 가맹점이 보낸 FDS 식별자가 시도에 저장되고 실제 P2 평가 기록까지 전달된다 (#325).
    @Test
    void submit_withRiskSignals_passesStoredSignalsToRealFds() {
        var signals = signals("kr");
        var receipt = flow.submit(command(UUID.randomUUID().toString(), signals));
        completed(receipt.paymentId());
        var stored = requests.findByPaymentId(receipt.paymentId()).orElseThrow().riskSignals();
        assertThat(stored.ipCountryCode()).isEqualTo("KR");
        assertThat(stored.buyerEmail()).isEqualTo(signals.buyerEmail()).isLowerCase();
        var fds = jdbc.queryForMap("""
                SELECT device_id, card_token, card_display_label, ip_country_code, ip_address, buyer_email
                FROM fds_evaluations WHERE payment_id=?
                """, receipt.paymentId());
        assertThat(fds)
                .containsEntry("device_id", stored.deviceId())
                .containsEntry("card_token", stored.cardToken())
                .containsEntry("card_display_label", stored.cardDisplayLabel())
                .containsEntry("ip_country_code", "KR")
                .containsEntry("ip_address", stored.ipAddress())
                .containsEntry("buyer_email", stored.buyerEmail());
    }

    // 차단 목록(R07)에 있는 카드 토큰으로 결제하면 실제 P2가 DENY하고 결제는 거절로 끝난다.
    @Test
    void submit_whenCardTokenBlocklisted_isDeniedByRealFds() {
        var signals = signals(null);
        jdbc.update("""
                INSERT INTO fds_blocklist_entries
                    (identifier_type, identifier_value, reason, active, created_at, expires_at)
                VALUES ('CARD_TOKEN', ?, 'payment test', TRUE, UTC_TIMESTAMP(6), NULL)
                """, signals.cardToken());
        var receipt = flow.submit(command(UUID.randomUUID().toString(), signals));
        assertThat(settled(receipt.paymentId())).isEqualTo(PaymentStatus.DENIED);
        assertThat(jdbc.queryForObject(
                        "SELECT result FROM fds_evaluations WHERE payment_id=?", String.class, receipt.paymentId()))
                .isEqualTo("DENY");
    }

    // 승인 이력이 있는 구매자가 새 단말기 · 새 카드 · 고위험 국가 IP로 결제하면 25+25+40점으로 DENY다.
    @Test
    void submit_withNewDeviceCardAndHighRiskCountry_isDeniedByRealFds() {
        var customer = UUID.randomUUID().toString();
        var approved = flow.submit(command(customer, signals(null)));
        completed(approved.paymentId());
        jdbc.update(
                "INSERT IGNORE INTO fds_high_risk_countries (country_code, active, created_at) VALUES ('XQ', TRUE, UTC_TIMESTAMP(6))");

        var risky = flow.submit(command(customer, signals("XQ")));
        assertThat(settled(risky.paymentId())).isEqualTo(PaymentStatus.DENIED);
        assertThat(jdbc.queryForMap(
                        "SELECT result, risk_score FROM fds_evaluations WHERE payment_id=?", risky.paymentId()))
                .containsEntry("result", "DENY")
                .containsEntry("risk_score", 90);
    }

    // 위험 신호가 제공된 정상 결제는 P2 평가에도 같은 스냅샷을 전달한다.
    @Test
    void submit_withProvidedRiskSignals_keepsSignalsInEvaluationSnapshot() {
        var receipt = flow.submit(command());
        completed(receipt.paymentId());
        assertThat(requests.findByPaymentId(receipt.paymentId())
                        .orElseThrow()
                        .riskSignals()
                        .deviceId())
                .isNotBlank();
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM fds_evaluations WHERE payment_id=? AND device_id IS NOT NULL"
                                + " AND card_token IS NOT NULL AND buyer_email IS NOT NULL",
                        Long.class,
                        receipt.paymentId()))
                .isEqualTo(1);
    }

    // DB 기본 풀 한도보다 많은 동일 키 요청도 최초 평가와 금융 기록을 한 번만 반영한다.
    @RepeatedTest(3)
    void submit_whenTwelveConcurrentRequests_createsOnePayment() throws Exception {
        var c = command();
        var start = new CountDownLatch(1);

        try (var pool = Executors.newFixedThreadPool(12)) {
            var futures = new ArrayList<Future<PaymentRequestAdmission>>();

            for (int i = 0; i < 12; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return flow.submit(c);
                }));
            }
            start.countDown();

            var first = futures.getFirst().get(60, TimeUnit.SECONDS);

            for (var future : futures) {
                assertThat(future.get(60, TimeUnit.SECONDS).paymentId()).isEqualTo(first.paymentId());
            }

            assertRecoveryCompleted(first.paymentId());
        }
    }
}
