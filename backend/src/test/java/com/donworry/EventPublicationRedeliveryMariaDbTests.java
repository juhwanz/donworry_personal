package com.donworry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import com.donworry.fds.api.FdsEvaluationFailureAnalyzed;
import com.donworry.settlement.api.PaymentRefundSucceeded;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.modulith.events.IncompleteEventPublications;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.transaction.event.TransactionalEventListener;

@Tag("mariadb")
@SpringBootTest(properties = "donworry.scheduling.enabled=false")
@Import({MariaDbTestContainerConfig.class, EventPublicationRedeliveryMariaDbTests.ListenerConfiguration.class})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class EventPublicationRedeliveryMariaDbTests {

    @Autowired
    EventPublicationRedelivery redelivery;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    NamedParameterJdbcTemplate namedJdbc;

    @Autowired
    IncompleteEventPublications publications;

    @Autowired
    TestListener listener;

    @Autowired
    MeterRegistry meters;

    private final Map<String, String> inserted = new ConcurrentHashMap<>();

    @AfterEach
    void removePublications() {
        inserted.keySet().forEach(id -> jdbc.update("DELETE FROM EVENT_PUBLICATION WHERE ID = ?", id));
        listener.clear();
    }

    @Test
    void startup_replaysPreviousProcessRowsEvenWhenSchedulingIsDisabled() throws InterruptedException {
        var published = insert("PUBLISHED", 0, false, TestEvent.class);
        var processing = insert("PROCESSING", 1, false, TestEvent.class);
        var resubmitted = insert("RESUBMITTED", 2, false, TestEvent.class);
        var failed = insert("FAILED", 1, false, TestEvent.class);
        var legacy = insert(null, null, false, TestEvent.class);
        var exhausted = insert("FAILED", 4, false, TestEvent.class);
        var manual = insert("PROCESSING", 1, false, FdsEvaluationFailureAnalyzed.class);
        var disabledRefund = insert("FAILED", 1, false, PaymentRefundSucceeded.class);
        var live = insert("PROCESSING", 1, true, TestEvent.class);
        var liveQueued = insert("RESUBMITTED", 2, true, TestEvent.class);
        double sentBefore = count("submitted");
        double completedBefore = count("completed");

        redelivery.recoverPreviousPublications();
        redelivery.retryGeneral();

        for (String id : new String[] {published, processing, resubmitted, failed, legacy}) {
            assertThat(status(id)).isEqualTo("COMPLETED");
            assertThat(listener.deliveries().get(inserted.get(id))).isEqualTo(1);
        }
        assertThat(listener.deliveries()).hasSize(5);
        assertThat(status(exhausted)).isEqualTo("FAILED");
        assertThat(status(manual)).isEqualTo("FAILED");
        assertThat(status(disabledRefund)).isEqualTo("FAILED");
        assertThat(status(live)).isEqualTo("PROCESSING");
        assertThat(status(liveQueued)).isEqualTo("RESUBMITTED");
        assertThat(count("submitted") - sentBefore).isEqualTo(5);
        assertThat(count("completed") - completedBefore).isEqualTo(5);
        assertThat(meters.get("donworry.event.redelivery.exhausted")
                        .tag("policy", "general")
                        .gauge()
                        .value())
                .isEqualTo(1);
    }

    @Test
    void startup_retriesTransientFailureInSameStartup() throws InterruptedException {
        var id = insert("PROCESSING", 1, false, TestEvent.class);
        var key = inserted.get(id);
        listener.failDeliveries(key, 1);
        double sentBefore = count("submitted");

        redelivery.recoverPreviousPublications();

        assertThat(status(id)).isEqualTo("COMPLETED");
        assertThat(listener.deliveries().get(key)).isEqualTo(2);
        assertThat(count("submitted") - sentBefore).isEqualTo(2);
    }

    @Test
    void startup_preservesUnreadablePublicationAndContinues() throws InterruptedException {
        var unreadable = insert("PROCESSING", 1, -120, TestEvent.class.getName(), "{");
        var valid = insert("PROCESSING", 1, false, TestEvent.class);

        redelivery.recoverPreviousPublications();

        assertThat(status(unreadable)).isEqualTo("FAILED");
        assertThat(attempts(unreadable)).isEqualTo(1);
        assertThat(status(valid)).isEqualTo("COMPLETED");
    }

    @Test
    void scheduledRetry_reachesNormalPublicationPastFullBatchOfUnknownTypes() throws InterruptedException {
        for (int index = 0; index < 16; index++) {
            insert("FAILED", 1, -120, "com.donworry.retired.OldEvent", "{}");
        }
        var valid = insert("FAILED", 1, false, TestEvent.class);

        redelivery.retryGeneral();

        assertThat(status(valid)).isEqualTo("COMPLETED");
        assertThat(listener.deliveries().get(inserted.get(valid))).isEqualTo(1);
    }

    @Test
    void startup_reportsExhaustionImmediatelyAfterFinalFailure() throws InterruptedException {
        var id = insert("PROCESSING", 2, false, TestEvent.class);
        listener.failDeliveries(inserted.get(id), 2);

        redelivery.recoverPreviousPublications();

        assertThat(status(id)).isEqualTo("FAILED");
        assertThat(attempts(id)).isEqualTo(4);
        assertThat(meters.get("donworry.event.redelivery.exhausted")
                        .tag("policy", "general")
                        .gauge()
                        .value())
                .isEqualTo(1);
    }

    @Test
    void startup_returnsAtDeadlineWhileSynchronousDeliveryFinishesOnce() throws InterruptedException {
        var slow = insert("PROCESSING", 1, -120, TestEvent.class.getName(), null);
        var later = insert("PROCESSING", 1, false, TestEvent.class);
        var release = listener.blockDelivery(inserted.get(slow));
        var startupMeters = new SimpleMeterRegistry();
        var startup = recoveryWith(startupMeters);
        try {
            assertTimeoutPreemptively(Duration.ofSeconds(13), startup::start);
            assertThat(startup.isRunning()).isTrue();
            assertThat(status(slow)).isEqualTo("PROCESSING");
            assertThat(status(later)).isEqualTo("FAILED");
            startup.retryGeneral();
            assertThat(attempts(slow)).isEqualTo(2);
            assertThat(attempts(later)).isEqualTo(1);
            release.countDown();
            await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
                assertThat(status(slow)).isEqualTo("COMPLETED");
                assertThat(startupMeters
                                .get("donworry.event.redelivery.completed")
                                .tag("policy", "general")
                                .counter()
                                .count())
                        .isEqualTo(1);
            });
            assertThat(listener.deliveries().get(inserted.get(slow))).isEqualTo(1);
            assertThat(status(later)).isEqualTo("FAILED");
        } finally {
            release.countDown();
            startup.stop();
            startupMeters.close();
        }
    }

    @Test
    void startup_observesAsyncExhaustionAfterDeadlineWithoutScheduling() {
        var id = insert("PROCESSING", 3, -120, TestEvent.class.getName(), null);
        jdbc.update("UPDATE EVENT_PUBLICATION SET LISTENER_ID = ? WHERE ID = ?", "redelivery-async-test-listener", id);
        var key = inserted.get(id);
        var release = listener.blockDelivery(key);
        listener.failDeliveries(key, 1);
        var startupMeters = new SimpleMeterRegistry();
        var startup = recoveryWith(startupMeters);
        try {
            assertTimeoutPreemptively(Duration.ofSeconds(13), startup::start);
            assertThat(status(id)).isEqualTo("PROCESSING");
            release.countDown();
            await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
                assertThat(status(id)).isEqualTo("FAILED");
                assertThat(startupMeters
                                .get("donworry.event.redelivery.exhausted")
                                .tag("policy", "general")
                                .gauge()
                                .value())
                        .isEqualTo(1);
            });
            assertThat(attempts(id)).isEqualTo(4);
        } finally {
            release.countDown();
            startup.stop();
            startupMeters.close();
        }
    }

    private EventPublicationRedelivery recoveryWith(MeterRegistry startupMeters) {
        return new EventPublicationRedelivery(
                namedJdbc, publications, startupMeters, 3, false, 10, 3, "insiderReportType");
    }

    private String insert(String status, Integer attempts, boolean live, Class<?> eventType) {
        return insert(status, attempts, live ? 0 : -60, eventType.getName(), null);
    }

    private String insert(String status, Integer attempts, int seconds, String eventType, String payload) {
        var id = UUID.randomUUID().toString();
        var key = UUID.randomUUID().toString();
        inserted.put(id, key);
        jdbc.update(
                """
                INSERT INTO EVENT_PUBLICATION
                    (ID, LISTENER_ID, EVENT_TYPE, SERIALIZED_EVENT, PUBLICATION_DATE, STATUS, COMPLETION_ATTEMPTS)
                VALUES (?, ?, ?, ?, TIMESTAMPADD(SECOND, ?, UTC_TIMESTAMP(6)), ?, ?)
                """,
                id,
                "redelivery-test-listener",
                eventType,
                payload == null ? "{\"key\":\"" + key + "\"}" : payload,
                seconds,
                status,
                attempts);
        return id;
    }

    private String status(String id) {
        return jdbc.queryForObject("SELECT STATUS FROM EVENT_PUBLICATION WHERE ID = ?", String.class, id);
    }

    private int attempts(String id) {
        return jdbc.queryForObject("SELECT COMPLETION_ATTEMPTS FROM EVENT_PUBLICATION WHERE ID = ?", Integer.class, id);
    }

    private double count(String suffix) {
        var counter = meters.find("donworry.event.redelivery." + suffix)
                .tag("policy", "general")
                .counter();
        return counter == null ? 0 : counter.count();
    }

    record TestEvent(String key) {}

    static class TestListener {
        private final Map<String, Integer> deliveries = new ConcurrentHashMap<>();
        private final Map<String, Integer> transientFailures = new ConcurrentHashMap<>();
        private final Map<String, CountDownLatch> blocked = new ConcurrentHashMap<>();

        public Map<String, Integer> deliveries() {
            return Map.copyOf(deliveries);
        }

        public void clear() {
            deliveries.clear();
            transientFailures.clear();
            blocked.clear();
        }

        public void failDeliveries(String key, int count) {
            transientFailures.put(key, count);
        }

        public CountDownLatch blockDelivery(String key) {
            var release = new CountDownLatch(1);
            blocked.put(key, release);
            return release;
        }

        @TransactionalEventListener(id = "redelivery-test-listener")
        public void receive(TestEvent event) {
            handle(event);
        }

        @ApplicationModuleListener(id = "redelivery-async-test-listener")
        public void receiveAsync(TestEvent event) {
            handle(event);
        }

        private void handle(TestEvent event) {
            deliveries.merge(event.key(), 1, Integer::sum);
            var release = blocked.remove(event.key());
            if (release != null) {
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
            }
            Integer remaining = transientFailures.computeIfPresent(event.key(), (key, count) -> count - 1);
            if (remaining != null && remaining >= 0) {
                throw new CannotAcquireLockException("test transient deadlock");
            }
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class ListenerConfiguration {
        @Bean
        TestListener redeliveryTestListener() {
            return new TestListener();
        }
    }
}
