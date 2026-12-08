package io.github.gagankashyap2.clinic;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.actuate.endpoint.web.WebEndpointsSupplier;
import org.springframework.boot.micrometer.metrics.test.autoconfigure.AutoConfigureMetrics;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.utility.MountableFile;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** US-13: metrics reach the dashboard, and neither they nor the management endpoints are public. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "logging.level.org.springframework.web=INFO")
@AutoConfigureMetrics
class MonitoringTest {

    private static final HttpClient HTTP = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Pattern ID =
            Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    @Autowired
    private WebEndpointsSupplier webEndpoints;

    @LocalServerPort
    private int apiPort;

    @LocalManagementPort
    private int managementPort;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        TestTokens.register(registry);
        TestDatabase.registerNew(registry);
        TestClinicalCrypto.register(registry);
    }

    // US-13: metrics and management endpoints are not publicly exposed.

    @Test
    void theApiPortAnswersHealthzAndNoOtherManagementEndpoint() throws Exception {
        assertThat(managementPort).isNotEqualTo(apiPort);
        HttpResponse<String> health = get(apiPort, "/healthz", null);
        assertThat(health.statusCode()).isEqualTo(200);
        // The status and nothing about the parts.
        assertThat(JSON.readTree(health.body()).propertyNames()).containsOnly("status");
        assertThat(health.body()).contains("\"UP\"").doesNotContain("components", "details", "diskSpace", "db");

        for (String path : List.of("/actuator", "/actuator/health", "/actuator/prometheus", "/actuator/metrics",
                "/actuator/env", "/healthz/db", "/healthz/diskSpace")) {
            for (String token : new String[] {null, bearer("PATIENT"), bearer("DOCTOR"), bearer("ADMIN")}) {
                HttpResponse<String> refused = get(apiPort, path, token);

                assertThat(refused.statusCode()).as(path).isIn(401, 403, 404);
                assertThat(refused.body()).doesNotContain("jvm_", "http_server_requests", "\"UP\"");
            }
        }
    }

    @Test
    void theManagementPortServesHealthAndMetricsOnly() throws Exception {
        assertThat(get(managementPort, "/actuator/health", null).statusCode()).isEqualTo(200);
        HttpResponse<String> metrics = get(managementPort, "/actuator/prometheus", null);
        assertThat(metrics.statusCode()).isEqualTo(200);
        assertThat(metrics.body()).contains("jvm_memory_used_bytes");

        for (String path : List.of("/actuator/env", "/actuator/metrics", "/actuator/heapdump", "/actuator/loggers",
                "/api/notes")) {
            assertThat(get(managementPort, path, null).statusCode()).as(path).isIn(401, 404);
        }
    }

    /** The security rules would also refuse any other endpoint, so what is exposed is checked on its own. */
    @Test
    void onlyHealthAndMetricsAreExposedOverHttp() {
        assertThat(webEndpoints.getEndpoints())
                .extracting(endpoint -> endpoint.getEndpointId().toString())
                .containsExactlyInAnyOrder("health", "prometheus");
    }

    @Test
    void requestLabelsNameRoutesAndNeverIds() throws Exception {
        UUID someId = UUID.randomUUID();
        UUID otherId = UUID.randomUUID();
        for (String path : List.of("/api/notes/" + someId, "/api/attachments/" + someId,
                "/api/doctor/patients/" + otherId + "/attachments/" + someId, "/api/bookings/" + someId,
                "/api/unknown/" + someId, "/api/consents/" + otherId + "?x=" + someId)) {
            for (String role : List.of("PATIENT", "DOCTOR")) {
                get(apiPort, path, bearer(role));
            }
            get(apiPort, path, null);
        }

        String metrics = get(managementPort, "/actuator/prometheus", null).body();

        assertThat(metrics).contains("uri=\"/api/notes/{id}\"", "uri=\"/api/attachments/{id}\"",
                "uri=\"/api/doctor/patients/{patientId}/attachments/{id}\"",
                "http_server_requests_seconds_bucket");
        assertThat(ID.matcher(metrics).results().map(result -> result.group()).toList()).isEmpty();
    }

    // US-13: Grafana shows live request, error and latency metrics.

    /**
     * The shipped Prometheus configuration, Grafana provisioning and dashboard, in the shipped images, with
     * only the scrape target pointed at this test's application and a shorter interval.
     */
    @Test
    void everyDashboardQueryReturnsLiveDataThroughGrafana() throws Exception {
        String shipped = Files.readString(Path.of("monitoring/prometheus.yml"));
        assertThat(shipped).contains("app:9091", "scrape_interval: 15s");
        String scraping = shipped.replace("app:9091", "host.docker.internal:" + managementPort)
                .replace("scrape_interval: 15s", "scrape_interval: 1s");
        String password = "test-" + UUID.randomUUID();

        try (Network network = Network.newNetwork();
                GenericContainer<?> prometheus = new GenericContainer<>(ComposeServices.image("prometheus"));
                GenericContainer<?> grafana = new GenericContainer<>(ComposeServices.image("grafana"))) {
            prometheus.withNetwork(network)
                    .withNetworkAliases("prometheus")
                    .withExtraHost("host.docker.internal", "host-gateway")
                    .withCopyToContainer(Transferable.of(scraping, 0444), "/etc/prometheus/prometheus.yml")
                    .withExposedPorts(9090)
                    .waitingFor(Wait.forHttp("/-/ready").forPort(9090))
                    .start();
            ComposeServices.environment("grafana").forEach((name, value) -> grafana.withEnv(name,
                    name.equals("GF_SECURITY_ADMIN_PASSWORD") ? password : value));
            grafana.withNetwork(network)
                    .withCopyFileToContainer(MountableFile.forHostPath("monitoring/grafana/provisioning", 0755),
                            "/etc/grafana/provisioning")
                    .withCopyFileToContainer(MountableFile.forHostPath("monitoring/grafana/dashboards", 0755),
                            "/etc/grafana/dashboards")
                    .withExposedPorts(3000)
                    .waitingFor(Wait.forHttp("/api/health").forPort(3000).withStartupTimeout(Duration.ofMinutes(3)))
                    .start();
            int port = grafana.getMappedPort(3000);
            String admin = "Basic " + Base64.getEncoder()
                    .encodeToString(("admin:" + password).getBytes(StandardCharsets.UTF_8));

            // No anonymous access, and not the default password.
            for (String path : List.of("/api/search", "/api/dashboards/uid/secure-clinic", "/api/datasources")) {
                assertThat(get(port, path, null).statusCode()).as(path).isEqualTo(401);
                assertThat(get(port, path, "Basic " + Base64.getEncoder()
                        .encodeToString("admin:admin".getBytes(StandardCharsets.UTF_8))).statusCode())
                        .isEqualTo(401);
            }

            HttpResponse<String> provisioned = get(port, "/api/dashboards/uid/secure-clinic", admin);
            assertThat(provisioned.statusCode()).isEqualTo(200);
            List<String> queries = new ArrayList<>();
            for (JsonNode panel : JSON.readTree(provisioned.body()).get("dashboard").get("panels")) {
                for (JsonNode target : panel.get("targets")) {
                    queries.add(target.get("expr").asString());
                }
            }
            // Requests, errors (4xx and 5xx) and latency (p50 and p95).
            assertThat(queries).hasSize(5);
            assertThat(String.join(" ", queries))
                    .contains("rate(http_server_requests_seconds_count", "status=~\"4..\"", "status=~\"5..\"",
                            "histogram_quantile(0.95");

            Instant deadline = Instant.now().plusSeconds(90);
            List<String> silent = new ArrayList<>(queries);
            double clientErrors = 0;
            while (!silent.isEmpty() || clientErrors <= 0) {
                assertThat(Instant.now()).as("no data for %s", silent).isBefore(deadline);
                // Live traffic: answers that succeed and answers that are refused.
                get(apiPort, "/healthz", null);
                get(apiPort, "/api/notes", null);
                Thread.sleep(500);
                silent.removeIf(query -> !values(port, admin, query).isEmpty());
                clientErrors = values(port, admin, queries.get(1)).stream().mapToDouble(Double::doubleValue)
                        .max().orElse(0);
            }
        }
    }

    /** The finite values a dashboard query gives now, asked through Grafana's own data source. */
    private static List<Double> values(int port, String authorization, String query) {
        String body = JSON.writeValueAsString(java.util.Map.of(
                "from", "now-5m",
                "to", "now",
                "queries", List.of(java.util.Map.of(
                        "refId", "A",
                        "datasource", java.util.Map.of("type", "prometheus", "uid", "prometheus"),
                        "expr", query,
                        "range", true,
                        "intervalMs", 1000,
                        "maxDataPoints", 300))));
        try {
            HttpResponse<String> answer = HTTP.send(HttpRequest
                    .newBuilder(URI.create("http://127.0.0.1:" + port + "/api/ds/query"))
                    .header("Authorization", authorization)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build(), HttpResponse.BodyHandlers.ofString());
            List<Double> values = new ArrayList<>();
            if (answer.statusCode() == 200) {
                for (JsonNode frame : JSON.readTree(answer.body()).get("results").get("A").get("frames")) {
                    JsonNode columns = frame.get("data").get("values");
                    if (columns.size() > 1) {
                        for (JsonNode value : columns.get(1)) {
                            // NaN and null are not data.
                            if (value.isNumber()) {
                                values.add(value.asDouble());
                            }
                        }
                    }
                }
            }
            return values;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static HttpResponse<String> get(int port, String path, String authorization)
            throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String bearer(String role) {
        return "Bearer " + TestTokens.sign(TestTokens.claims(UUID.randomUUID(), role).build());
    }
}
