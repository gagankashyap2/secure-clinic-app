package io.github.gagankashyap2.clinic;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.testcontainers.utility.DockerImageName;
import org.yaml.snakeyaml.Yaml;

/** The compose file as shipped, so that tests run the images and settings it names. */
public final class ComposeServices {

    private ComposeServices() {
    }

    public static Map<String, Object> file() {
        try {
            return new Yaml().load(Files.readString(Path.of("docker-compose.yml")));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Map<String, Object>> services() {
        return (Map<String, Map<String, Object>>) file().get("services");
    }

    public static DockerImageName image(String service) {
        return DockerImageName.parse((String) services().get(service).get("image"));
    }

    @SuppressWarnings("unchecked")
    public static Map<String, String> environment(String service) {
        return (Map<String, String>) services().get(service).get("environment");
    }

    @SuppressWarnings("unchecked")
    public static List<String> list(String service, String key) {
        return (List<String>) services().get(service).get(key);
    }
}
