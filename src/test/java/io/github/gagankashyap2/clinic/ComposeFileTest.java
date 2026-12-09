package io.github.gagankashyap2.clinic;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

class ComposeFileTest {

    @Test
    void applicationGetsOnlyTheConfiguredClinicalKeyringVariables() throws IOException {
        Map<?, ?> app = (Map<?, ?>) services("docker-compose.yml").get("app");
        Map<?, ?> environment = (Map<?, ?>) app.get("environment");

        assertThat(environment.get("CLINICAL_KEK_ACTIVE_VERSION"))
                .isEqualTo("${CLINICAL_KEK_ACTIVE_VERSION:-1}");
        assertThat(environment.get("CLINICAL_KEK_KEYS_JSON"))
                .isEqualTo("${CLINICAL_KEK_KEYS_JSON:?CLINICAL_KEK_KEYS_JSON must be set in .env}");
    }

    @Test
    void onlyTheOneShotMigrateServiceHoldsTheOwnersPassword() throws IOException {
        Map<?, ?> services = services("docker-compose.yml");
        Map<?, ?> app = (Map<?, ?>) services.get("app");
        Map<?, ?> environment = (Map<?, ?>) app.get("environment");

        assertThat(environment.get("SPRING_DATASOURCE_USERNAME")).isEqualTo("clinic_runtime");
        assertThat(environment.get("SPRING_DATASOURCE_PASSWORD"))
                .isEqualTo("${DB_RUNTIME_PASSWORD:?DB_RUNTIME_PASSWORD must be set in .env}");
        assertThat(environment.values().toString()).doesNotContain("POSTGRES_PASSWORD", "POSTGRES_USER");
        assertThat(app.containsKey("env_file")).isFalse();
        assertThat(((Map<?, ?>) app.get("depends_on")).get("migrate"))
                .isEqualTo(Map.of("condition", "service_completed_successfully"));
        assertThat(((Map<?, ?>) services.get("migrate")).get("command")).isEqualTo(List.of("migrate"));
        assertThat(app.get("volumes")).isEqualTo(List.of("audit_head:/var/lib/clinic/audit"));
    }

    // US-13: nothing internal is published, and each service reaches only what it needs.

    @Test
    void onlyTheApiKeycloakAndGrafanaArePublishedAndOnLoopback() {
        var services = ComposeServices.services();

        assertThat(services.keySet()).containsExactlyInAnyOrder(
                "migrate", "app", "keycloak", "db", "object-store", "prometheus", "grafana");
        assertThat(ComposeServices.list("app", "ports")).containsExactly("127.0.0.1:8080:8080");
        assertThat(ComposeServices.list("keycloak", "ports")).containsExactly("127.0.0.1:${KEYCLOAK_PORT:-8081}:8080");
        assertThat(ComposeServices.list("grafana", "ports")).containsExactly("127.0.0.1:${GRAFANA_PORT:-3000}:3000");
        for (String internal : List.of("migrate", "db", "object-store", "prometheus")) {
            assertThat(services.get(internal)).doesNotContainKeys("ports");
        }
        assertThat(services.values()).allSatisfy(service -> assertThat(service)
                .doesNotContainKeys("network_mode", "expose", "privileged", "env_file"));
    }

    @Test
    void theStoreAndPrometheusAreOnPrivateNetworks() {
        Map<?, ?> networks = (Map<?, ?>) ComposeServices.file().get("networks");
        assertThat(((Map<?, ?>) networks.get("object_store")).get("internal")).isEqualTo(true);
        assertThat(((Map<?, ?>) networks.get("monitoring")).get("internal")).isEqualTo(true);

        assertThat(membersOf("object_store")).containsExactlyInAnyOrder("app", "migrate", "object-store");
        assertThat(membersOf("monitoring")).containsExactlyInAnyOrder("app", "prometheus", "grafana");
        assertThat(membersOf("grafana_host")).containsExactly("grafana");
        assertThat(ComposeServices.list("object-store", "networks")).containsExactly("object_store");
        assertThat(ComposeServices.list("prometheus", "networks")).containsExactly("monitoring");
    }

    @Test
    void eachServiceGetsOnlyItsOwnStoreSecret() {
        assertThat(ComposeServices.environment("app").toString())
                .contains("${OBJECT_STORE_APP_SECRET:?")
                .doesNotContain("OBJECT_STORE_SETUP_SECRET", "GRAFANA", "MANAGEMENT_");
        assertThat(ComposeServices.environment("migrate").toString())
                .contains("${OBJECT_STORE_SETUP_SECRET:?")
                .doesNotContain("OBJECT_STORE_APP_SECRET");
        assertThat(ComposeServices.environment("object-store")).containsOnlyKeys(
                "OBJECT_STORE_SETUP_SECRET", "OBJECT_STORE_APP_SECRET");
        // The reviewed start script, and nothing else, decides how the store runs.
        assertThat(ComposeServices.list("object-store", "entrypoint"))
                .containsExactly("/bin/sh", "/usr/local/bin/object-store.sh");
        assertThat(ComposeServices.services().get("object-store")).doesNotContainKey("command");
        assertThat(ComposeServices.list("object-store", "volumes"))
                .containsExactly("object_data:/data", "./scripts/object-store.sh:/usr/local/bin/object-store.sh:ro");
    }

    @Test
    void grafanaNeedsThePasswordAndDownloadsNothing() {
        assertThat(ComposeServices.environment("grafana"))
                .containsEntry("GF_SECURITY_ADMIN_PASSWORD",
                        "${GRAFANA_ADMIN_PASSWORD:?GRAFANA_ADMIN_PASSWORD must be set in .env}")
                .containsEntry("GF_AUTH_ANONYMOUS_ENABLED", "false")
                .containsEntry("GF_USERS_ALLOW_SIGN_UP", "false")
                .containsEntry("GF_PLUGINS_PREINSTALL_DISABLED", "true");
    }

    @Test
    void imagesArePinnedAndThePortsAgree() throws IOException {
        assertThat(ComposeServices.services().values().stream().map(service -> service.get("image"))
                .filter(java.util.Objects::nonNull))
                .hasSize(5)
                .allSatisfy(image -> assertThat((String) image).matches(".+:[^@]+@sha256:[0-9a-f]{64}"));
        assertThat(Files.readString(Path.of("src/main/resources/application.properties")))
                .contains("management.server.port=${MANAGEMENT_PORT:9091}");
        assertThat(Files.readString(Path.of("monitoring/prometheus.yml")))
                .contains("targets: [\"app:9091\"]", "metrics_path: /actuator/prometheus");
        assertThat(Files.readString(Path.of("Dockerfile")))
                .contains("GET /healthz HTTP/1.0", "EXPOSE 8080")
                .doesNotContain("9091");
    }

    private static List<String> membersOf(String network) {
        return ComposeServices.services().entrySet().stream()
                .filter(service -> service.getValue().get("networks") instanceof List<?> joined
                        && joined.contains(network))
                .map(Map.Entry::getKey)
                .toList();
    }

    private static Map<?, ?> services(String file) throws IOException {
        Map<String, Map<?, ?>> compose = new Yaml().load(Files.readString(Path.of(file)));
        return compose.get("services");
    }
}
