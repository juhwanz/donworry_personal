package com.donworry.identity.onboarding.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.donworry.MariaDbTestContainerConfig;
import com.donworry.identity.onboarding.exception.ApplicationErrorCode;
import com.donworry.identity.onboarding.exception.ApplicationException;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

@Tag("mariadb")
@SpringBootTest
@Import(MariaDbTestContainerConfig.class)
class ApplicationRateLimitMariaDbTests {
    @Autowired
    ApplicationRateLimitService limits;

    @Autowired
    JdbcTemplate jdbc;

    // 같은 IP로 처음 요청 10개가 동시에 와도 행은 하나만 생기고, 1시간 5회만 통과한다.
    @Test
    void concurrentFirstSubmissions_createOneRow_andAllowOnlyFive() throws Exception {
        String ip = "test-" + UUID.randomUUID();
        var start = new CountDownLatch(1);
        var results = new ArrayList<Future<Boolean>>();

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 10; i++) {
                results.add(executor.submit(() -> {
                    start.await();
                    try {
                        limits.submission(ip);
                        return true;
                    } catch (ApplicationException e) {
                        assertThat(e.getErrorCode()).isEqualTo(ApplicationErrorCode.RATE_LIMITED);
                        return false;
                    }
                }));
            }
            start.countDown();

            int allowed = 0;
            for (var result : results) if (result.get()) allowed++;
            assertThat(allowed).isEqualTo(5);
        }

        Integer rows = jdbc.queryForObject(
                "SELECT COUNT(*) FROM application_rate_limits WHERE scope = 'SUBMIT_IP' AND subject_hash = ?",
                Integer.class,
                ApplicationTokenCodec.hash(ip));
        assertThat(rows).isEqualTo(1);
    }
}
