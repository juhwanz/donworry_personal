package com.donworry.fds.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.donworry.MariaDbTestContainerConfig;
import com.donworry.fds.api.FdsEvaluationRequest;
import com.donworry.fds.api.FdsEvaluationResponse;
import com.donworry.fds.api.FdsEvaluator;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

@Tag("mariadb")
@SpringBootTest
@Import(MariaDbTestContainerConfig.class)
class FdsConcurrentEvaluationMariaDbTests {
    @Autowired
    FdsEvaluator evaluator;

    @Autowired
    JdbcTemplate jdbc;

    private final String customerRef = UUID.randomUUID().toString();

    @AfterEach
    void cleanUp() {
        jdbc.update("""
                DELETE FROM fds_rule_hits WHERE evaluation_id IN (
                    SELECT evaluation_id FROM fds_evaluations WHERE merchant_id = ? AND customer_ref = ?
                )
                """, 1L, customerRef);
        jdbc.update("DELETE FROM fds_evaluations WHERE merchant_id = ? AND customer_ref = ?", 1L, customerRef);
        jdbc.update(
                "DELETE FROM fds_customer_evaluation_locks WHERE merchant_id = ? AND customer_ref = ?",
                1L,
                customerRef);
    }

    // 동일 고객의 서로 다른 결제 세 건을 동시에 평가해 반복 결제 탐지가 누락되는지 확인한다.
    @RepeatedTest(3)
    void evaluate_whenThreeConcurrentPayments_detectsRepeatedPayment() throws Exception {
        var requestedAt = Instant.now().truncatedTo(ChronoUnit.MICROS);
        var start = new CyclicBarrier(3);

        try (var pool = Executors.newFixedThreadPool(3)) {
            var futures = new ArrayList<Future<FdsEvaluationResponse>>();
            for (int i = 0; i < 3; i++) {
                var request = FdsEvaluationRequest.builder()
                        .evaluationRequestId(UUID.randomUUID())
                        .paymentId(1_000_000L + i)
                        .merchantId(1L)
                        .customerRef(customerRef)
                        .amount(500_000L)
                        .paymentRequestedAt(requestedAt)
                        .build();
                futures.add(pool.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    return evaluator.evaluate(request);
                }));
            }

            var scores = new ArrayList<Integer>();
            for (var future : futures) {
                scores.add(future.get(60, TimeUnit.SECONDS).riskScore());
            }
            assertThat(scores).containsExactlyInAnyOrder(30, 30, 60);
        }
    }
}
