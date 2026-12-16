package com.donworry;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Objects;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.MigrationState;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

// 빈 MariaDB에서 앱을 기동해 migration 전체 적용 + JPA validate를 확인한다
// 컨텍스트가 뜨는 것 자체가 1차 검사: SQL 오류·버전 충돌·Entity 불일치면 여기서 실패
// 웹 환경은 기본값(MOCK) — NONE이면 SecurityConfig가 받는 HttpSecurity Bean이 없어 기동 실패
@Tag("mariadb")
@SpringBootTest
@Import(MariaDbTestContainerConfig.class)
class FlywayMigrationTests {

    @Autowired
    Flyway flyway;

    @Autowired
    JdbcTemplate jdbcTemplate;

    // 모든 migration이 성공으로 적용되고 대기 중인 것이 없다
    @Test
    void migrations_allApplied_noPending() {
        MigrationInfo[] applied = flyway.info().applied();

        assertThat(applied).isNotEmpty();
        assertThat(Arrays.stream(applied).map(MigrationInfo::getState))
                .as("실패·누락된 migration이 없어야 한다")
                .allMatch(state -> state == MigrationState.SUCCESS || state == MigrationState.OUT_OF_ORDER);
        assertThat(flyway.info().pending()).isEmpty();
    }

    // 적용된 migration과 파일의 체크섬이 일치한다
    @Test
    void migrations_applied_checksumsMatchFiles() {
        // 병합된 파일을 고치면 여기서 잡힌다 (CI의 git diff 검사와 이중 방어)
        assertThat(flyway.validateWithResult().validationSuccessful).isTrue();
    }

    // Modulith 이벤트 테이블은 Flyway가 대문자 이름으로 만든다
    @Test
    void eventPublicationTable_createdByFlyway_inUppercase() {
        // Modulith SQL이 EVENT_PUBLICATION을 대문자로 조회하므로 이름이 정확히 같아야 한다
        Integer count = jdbcTemplate.queryForObject("""
                SELECT COUNT(*)
                FROM information_schema.tables
                WHERE table_schema = DATABASE()
                  AND BINARY table_name = 'EVENT_PUBLICATION'
                """, Integer.class);

        assertThat(count).isOne();
    }

    // 기존 발행 중 FDS에서 완료한 접근 이벤트만 처리 기록으로 옮긴다
    @Test
    @Transactional
    void insiderAccessReceipts_backfillOnlyCompletedDetection() throws IOException {
        String detectionListener = "com.donworry.fds.listener.StaffAccessRecordedListener"
                + ".on(com.donworry.identity.api.StaffAccessRecorded)";
        insertAccessPublication(detectionListener, 990_001L, true);
        insertAccessPublication(detectionListener, 990_001L, true);
        insertAccessPublication(detectionListener, 990_002L, false);
        insertAccessPublication("other.listener", 990_003L, true);

        try (var script = Objects.requireNonNull(getClass()
                .getResourceAsStream("/db/migration/V20261215_212517__backfill_insider_access_event_receipts.sql"))) {
            jdbcTemplate.update(new String(script.readAllBytes(), StandardCharsets.UTF_8));
        }

        assertThat(jdbcTemplate.queryForList("""
                SELECT access_event_id
                FROM insider_access_event_receipts
                WHERE access_event_id BETWEEN 990001 AND 990003
                """, Long.class)).containsExactly(990_001L);
    }

    private void insertAccessPublication(String listenerId, long eventId, boolean completed) {
        jdbcTemplate.update("""
                INSERT INTO EVENT_PUBLICATION
                    (ID, LISTENER_ID, EVENT_TYPE, SERIALIZED_EVENT, PUBLICATION_DATE, COMPLETION_DATE)
                VALUES (UUID(), ?, 'com.donworry.identity.api.StaffAccessRecorded',
                    JSON_OBJECT('eventId', ?), UTC_TIMESTAMP(6), IF(?, UTC_TIMESTAMP(6), NULL))
                """, listenerId, eventId, completed);
    }
}
