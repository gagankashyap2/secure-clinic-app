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

    private static Map<?, ?> services(String file) throws IOException {
        Map<String, Map<?, ?>> compose = new Yaml().load(Files.readString(Path.of(file)));
        return compose.get("services");
    }
}
