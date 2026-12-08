package io.github.gagankashyap2.clinic;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

class ComposeFileTest {

    @Test
    void onlyTheOptInOverrideGivesAContainerTheNvidiaKey() throws IOException {
        assertThat(services("docker-compose.yml").toString()).doesNotContain("NVIDIA_API_KEY");
        assertThat(services("docker-compose.llm.yml")).isEqualTo(Map.of("app", Map.of("environment",
                Map.of("NVIDIA_API_KEY", "${NVIDIA_API_KEY:?Set NVIDIA_API_KEY in your shell}"))));
    }

    @Test
    void applicationGetsOnlyTheConfiguredClinicalKeyringVariables() throws IOException {
        Map<?, ?> app = (Map<?, ?>) services("docker-compose.yml").get("app");
        Map<?, ?> environment = (Map<?, ?>) app.get("environment");

        assertThat(environment.get("CLINICAL_KEK_ACTIVE_VERSION"))
                .isEqualTo("${CLINICAL_KEK_ACTIVE_VERSION:-1}");
        assertThat(environment.get("CLINICAL_KEK_KEYS_JSON"))
                .isEqualTo("${CLINICAL_KEK_KEYS_JSON:?CLINICAL_KEK_KEYS_JSON must be set in .env}");
    }

    private static Map<?, ?> services(String file) throws IOException {
        Map<String, Map<?, ?>> compose = new Yaml().load(Files.readString(Path.of(file)));
        return compose.get("services");
    }
}
