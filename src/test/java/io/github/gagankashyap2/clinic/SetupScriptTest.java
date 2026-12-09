package io.github.gagankashyap2.clinic;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Runs the setup script of this operating system (PowerShell on Windows, bash elsewhere) in a copy of
 * the project, with a stand-in for docker, and checks what it does to .env.
 */
class SetupScriptTest {

    private static final boolean WINDOWS = System.getProperty("os.name").startsWith("Windows");

    @TempDir
    private Path project;

    @BeforeEach
    void copyProject() throws IOException {
        Files.createDirectories(project.resolve("scripts"));
        Files.createDirectories(project.resolve("bin"));
        for (String file : List.of(".env.example", "scripts/setup.sh", "scripts/setup.ps1")) {
            Files.copy(Path.of(file), project.resolve(file));
        }
        Path docker = project.resolve(WINDOWS ? "bin/docker.cmd" : "bin/docker");
        Files.writeString(docker, WINDOWS ? "@exit /b 0\r\n" : "#!/bin/sh\nexit 0\n");
        assertThat(docker.toFile().setExecutable(true)).isTrue();
    }

    @Test
    void newEnvFileGetsARandomValueForEveryPlaceholder() throws Exception {
        runSetup();

        List<String> lines = Files.readAllLines(project.resolve(".env"));
        assertThat(keys(lines)).containsExactlyElementsOf(keys(Files.readAllLines(Path.of(".env.example"))));
        assertThat(lines).noneMatch(line -> line.endsWith("=change-me"));
        assertThat(lines.stream().filter(line -> line.matches("\\w+(PASSWORD|SECRET)=[A-Za-z0-9_-]{32}"))
                .map(line -> line.substring(line.indexOf('=') + 1))
                .distinct())
                .hasSize(10);
        assertThat(lines).anyMatch(line -> line.matches("DB_RUNTIME_PASSWORD=[A-Za-z0-9_-]{32}"))
                .anyMatch(line -> line.matches("OBJECT_STORE_SETUP_SECRET=[A-Za-z0-9_-]{32}"))
                .anyMatch(line -> line.matches("OBJECT_STORE_APP_SECRET=[A-Za-z0-9_-]{32}"))
                .anyMatch(line -> line.matches("GRAFANA_ADMIN_PASSWORD=[A-Za-z0-9_-]{32}"));
        assertThat(lines).filteredOn(line -> line.startsWith("CLINICAL_KEK_KEYS_JSON="))
                .singleElement()
                .asString()
                .matches("CLINICAL_KEK_KEYS_JSON=\\{\"1\":\"[A-Za-z0-9+/]{43}=\"\\}");
    }

    @Test
    void existingEnvFileIsCompletedWithoutTouchingRealValues() throws Exception {
        String kept = "POSTGRES_PASSWORD=kept-" + UUID.randomUUID();
        Files.writeString(project.resolve(".env"),
                kept + "\nKEYCLOAK_ADMIN_PASSWORD=change-me\nKEYCLOAK_PORT=9999\nOWN_SETTING=mine");

        runSetup();

        List<String> lines = Files.readAllLines(project.resolve(".env"));
        assertThat(lines).contains(kept, "KEYCLOAK_PORT=9999", "OWN_SETTING=mine");
        assertThat(lines).noneMatch(line -> line.endsWith("=change-me"));
        assertThat(keys(lines))
                .containsAll(keys(Files.readAllLines(Path.of(".env.example"))))
                .doesNotHaveDuplicates();

        runSetup();
        assertThat(Files.readAllLines(project.resolve(".env"))).isEqualTo(lines);
    }

    private static List<String> keys(List<String> lines) {
        return lines.stream()
                .filter(line -> line.matches("\\w+=.*"))
                .map(line -> line.substring(0, line.indexOf('=')))
                .toList();
    }

    private void runSetup() throws IOException, InterruptedException {
        List<String> command = WINDOWS
                ? List.of("powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", "scripts\\setup.ps1")
                : List.of("bash", "scripts/setup.sh");
        Path log = project.resolve("setup.log");
        ProcessBuilder builder = new ProcessBuilder(command)
                .directory(project.toFile())
                .redirectErrorStream(true)
                .redirectOutput(log.toFile());
        builder.environment().merge("PATH", project.resolve("bin").toString(),
                (path, bin) -> bin + File.pathSeparator + path);
        Process process = builder.start();

        assertThat(process.waitFor(60, TimeUnit.SECONDS)).isTrue();
        assertThat(process.exitValue()).as(Files.readString(log)).isZero();
    }
}
