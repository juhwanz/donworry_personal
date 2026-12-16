package com.donworry;

import static org.assertj.core.api.Assertions.assertThat;

import com.donworry.fds.api.FdsEvaluationFailureAnalyzed;
import com.donworry.settlement.api.PaymentRefundSucceeded;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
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
        listener.failNextDelivery(key);
        double sentBefore = count("submitted");

        redelivery.recoverPreviousPublications();

        assertThat(status(id)).isEqualTo("COMPLETED");
        assertThat(listener.deliveries().get(key)).isEqualTo(2);
        assertThat(count("submitted") - sentBefore).isEqualTo(2);
    }

    private String insert(String status, Integer attempts, boolean live, Class<?> eventType) {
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
                eventType.getName(),
                "{\"key\":\"" + key + "\"}",
                live ? 0 : -60,
                status,
                attempts);
        return id;
    }

    private String status(String id) {
        return jdbc.queryForObject("SELECT STATUS FROM EVENT_PUBLICATION WHERE ID = ?", String.class, id);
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
        private final Set<String> transientFailures = ConcurrentHashMap.newKeySet();

        public Map<String, Integer> deliveries() {
            return Map.copyOf(deliveries);
        }

        public void clear() {
            deliveries.clear();
            transientFailures.clear();
        }

        public void failNextDelivery(String key) {
            transientFailures.add(key);
        }

        @TransactionalEventListener(id = "redelivery-test-listener")
        public void receive(TestEvent event) {
            deliveries.merge(event.key(), 1, Integer::sum);
            if (transientFailures.remove(event.key())) {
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
