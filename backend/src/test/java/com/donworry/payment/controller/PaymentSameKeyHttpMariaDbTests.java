package com.donworry.payment.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

import com.donworry.MariaDbTestContainerConfig;
import com.donworry.identity.dto.MerchantKeyMaterial;
import com.donworry.identity.dto.MerchantSignedRequest;
import com.donworry.identity.service.MerchantHmacSigner;
import com.donworry.identity.service.MerchantIntegrationTestFixtures;
import com.donworry.identity.service.MerchantSecretService;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.json.JsonMapper;

@Tag("mariadb")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "payment.http.enabled=true")
@Import(MariaDbTestContainerConfig.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class PaymentSameKeyHttpMariaDbTests {
    private static final long MERCHANT_ID = 9991L;
    private static final String MERCHANT_CODE = "HMAC9991";
    private static final String PATH = "/api/payments";

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    JsonMapper mapper;

    @MockitoBean
    MerchantSecretService secrets;

    private final byte[] signingKey = "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8);
    private final HttpClient client = HttpClient.newHttpClient();

    @BeforeEach
    void setup() {
        jdbc.update("""
                INSERT INTO merchants (merchant_id, merchant_code, display_name, status, pg_fee_rate,
                    secret_reference, created_at)
                VALUES (?, ?, 'concurrent payment test', 'ACTIVE', 0.01, 'DONWORRY_MERCHANT_HMAC_TEST', UTC_TIMESTAMP(6))
                ON DUPLICATE KEY UPDATE status = 'ACTIVE'
                """, MERCHANT_ID, MERCHANT_CODE);
        MerchantIntegrationTestFixtures.installKey(jdbc, MERCHANT_ID, signingKey);
        when(secrets.resolve(anyString())).thenReturn(new MerchantKeyMaterial(signingKey, 1));
    }

    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE FROM merchant_request_nonces WHERE merchant_id = ?", MERCHANT_ID);
        jdbc.update("DELETE FROM merchant_integrations WHERE merchant_id = ?", MERCHANT_ID);
        jdbc.update("DELETE FROM merchants WHERE merchant_id = ?", MERCHANT_ID);
    }

    // 실제 HMAC과 기본 DB 풀에서 동일 키 12건 모두 기존 결제를 반환하고 금융 기록을 한 번만 남긴다.
    @RepeatedTest(3)
    void submit_whenTwelveSignedRequestsShareKey_returnsOnePayment() throws Exception {
        String order = UUID.randomUUID().toString();
        String key = UUID.randomUUID().toString();
        String body = mapper.writeValueAsString(Map.of(
                "orderRef",
                order,
                "customerRef",
                Long.toString(ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE)),
                "amount",
                1000,
                "orderCreatedAt",
                Instant.now().minusSeconds(1).truncatedTo(ChronoUnit.MICROS).toString()));
        var start = new CyclicBarrier(12);
        var ids = new ArrayList<Long>();
        try (var pool = Executors.newFixedThreadPool(12)) {
            var futures = new ArrayList<Future<HttpResponse<String>>>();
            for (int i = 0; i < 12; i++) {
                futures.add(pool.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    return submit(key, body);
                }));
            }
            for (var future : futures) {
                var response = future.get(60, TimeUnit.SECONDS);
                assertThat(response.statusCode()).as(response.body()).isIn(200, 202);
                ids.add(mapper.readTree(response.body()).path("paymentId").asLong());
            }
        }
        long id = ids.getFirst();
        assertThat(id).isPositive();
        assertThat(ids).containsOnly(id);
        await().atMost(Duration.ofSeconds(15))
                .untilAsserted(() -> assertThat(jdbc.queryForObject(
                                "SELECT status FROM payments WHERE payment_id = ?", String.class, id))
                        .isEqualTo("CAPTURED"));
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM payments WHERE merchant_id = ? AND order_ref = ?",
                        Long.class,
                        MERCHANT_ID,
                        order))
                .isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT authorization_ref FROM payments WHERE payment_id = ?", String.class, id))
                .isNotBlank();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fds_evaluations WHERE payment_id = ?", Long.class, id))
                .isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM captures WHERE payment_id = ?", Long.class, id))
                .isEqualTo(1);
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM settlements s JOIN captures c ON c.capture_id = s.capture_id
                WHERE c.payment_id = ? AND s.status = 'SCHEDULED'
                """, Long.class, id)).isEqualTo(1);
        var replay = submit(key, body);
        assertThat(replay.statusCode()).isEqualTo(200);
        assertThat(mapper.readTree(replay.body()).path("paymentId").asLong()).isEqualTo(id);
    }

    private HttpResponse<String> submit(String key, String body) throws Exception {
        String timestamp = Long.toString(Instant.now().getEpochSecond());
        String nonce = UUID.randomUUID().toString();
        var signed = new MerchantSignedRequest(
                MERCHANT_CODE,
                timestamp,
                nonce,
                "",
                "POST",
                PATH,
                "application/json",
                key,
                body.getBytes(StandardCharsets.UTF_8));
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + PATH))
                .timeout(Duration.ofSeconds(60))
                .header("Content-Type", "application/json")
                .header("X-Merchant-Code", MERCHANT_CODE)
                .header("X-Timestamp", timestamp)
                .header("X-Nonce", nonce)
                .header("X-Signature", HexFormat.of().formatHex(MerchantHmacSigner.sign(signingKey, signed)))
                .header("Idempotency-Key", key)
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }
}
