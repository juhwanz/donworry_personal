package com.donworry.identity.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.donworry.MariaDbTestContainerConfig;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;

@Tag("mariadb")
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"management.server.port=0", "donworry.monitoring.scrape-password=local-scrape-test"})
@ActiveProfiles("load-test-monitoring")
@Import(MariaDbTestContainerConfig.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class MonitoringSecurityMariaDbTests {
    @LocalServerPort
    int appPort;

    @Value("${local.management.port}")
    int managementPort;

    private final HttpClient client = HttpClient.newHttpClient();

    // 인증한 수집 계정만 관리 포트의 정확한 GET 경로에서 지표를 받는다.
    @Test
    void scrape_whenRequestedOnBothPorts_requiresManagementPortAndCredentials() throws Exception {
        var scrape = request(managementPort, "GET", "/actuator/prometheus", "local-scrape-test");
        assertThat(scrape.statusCode()).isEqualTo(200);
        assertThat(scrape.body()).contains("jvm_memory_used_bytes", "hikaricp_connections_active");
        assertThat(request(managementPort, "GET", "/actuator/prometheus", null).statusCode())
                .isEqualTo(401);
        assertThat(request(managementPort, "GET", "/actuator/prometheus", "wrong")
                        .statusCode())
                .isEqualTo(401);
        assertThat(request(managementPort, "HEAD", "/actuator/prometheus", "local-scrape-test")
                        .statusCode())
                .isEqualTo(403);
        assertThat(request(managementPort, "GET", "/actuator/health", "local-scrape-test")
                        .statusCode())
                .isEqualTo(403);
        assertThat(request(appPort, "GET", "/actuator/prometheus", "local-scrape-test")
                        .statusCode())
                .isEqualTo(401);
    }

    private HttpResponse<String> request(int port, String method, String path, String password) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .method(method, HttpRequest.BodyPublishers.noBody());
        if (password != null) {
            var credentials = ("prometheus:" + password).getBytes(StandardCharsets.UTF_8);
            request.header("Authorization", "Basic " + Base64.getEncoder().encodeToString(credentials));
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
