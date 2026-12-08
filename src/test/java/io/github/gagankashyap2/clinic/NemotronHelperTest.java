package io.github.gagankashyap2.clinic;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Runs the helper script in a copy of the project, with a function that takes the place of
 * Invoke-WebRequest: it records the call and fails, so nothing reaches the network.
 */
class NemotronHelperTest {

    private static final boolean WINDOWS = System.getProperty("os.name").startsWith("Windows");
    private static final String SCRIPT = "scripts/nemotron-helper.ps1";

    @TempDir
    private Path project;

    @BeforeEach
    void copyScript() throws IOException {
        Files.createDirectories(project.resolve("scripts"));
        Files.copy(Path.of(SCRIPT), project.resolve(SCRIPT));
    }

    @ParameterizedTest
    @ValueSource(strings = {"CI", "GITHUB_ACTIONS"})
    void refusesToRunInCiWithoutAnyRequest(String variable) throws Exception {
        assertThat(run(variable)).isNotZero();
        assertThat(project.resolve("called")).doesNotExist();
        assertThat(Files.readString(project.resolve("helper.log"))).contains("does not run in CI");
    }

    /** Control for the test above: outside CI the same run does reach the stand-in. */
    @Test
    void sendsARequestOutsideCi() throws Exception {
        assertThat(run(null)).isNotZero();
        assertThat(project.resolve("called")).exists();
        assertThat(Files.readString(project.resolve("helper.log")))
                .contains("The request failed.")
                .doesNotContain("fake-key-for-tests", "marker-upstream");
    }

    @Test
    void noWorkflowCallsTheHelper() throws IOException {
        try (Stream<Path> files = Files.walk(Path.of(".github"))) {
            List<Path> read = files.filter(Files::isRegularFile).toList();
            assertThat(read).contains(Path.of(".github", "workflows", "ci.yml"));
            for (Path file : read) {
                assertThat(Files.readString(file)).as(file.toString()).doesNotContain("nemotron");
            }
        }
    }

    private int run(String ciVariable) throws IOException, InterruptedException {
        String command = "function Invoke-WebRequest { Set-Content called x; throw 'marker-upstream' }; "
                + "& ./" + SCRIPT + " -Topic 'synthetic topic'; exit $LASTEXITCODE";
        ProcessBuilder builder = new ProcessBuilder(WINDOWS ? "powershell" : "pwsh", "-NoProfile",
                "-ExecutionPolicy", "Bypass", "-Command", command)
                .directory(project.toFile())
                .redirectErrorStream(true)
                .redirectOutput(project.resolve("helper.log").toFile());
        builder.environment().remove("CI");
        builder.environment().remove("GITHUB_ACTIONS");
        builder.environment().put("NVIDIA_API_KEY", "fake-key-for-tests");
        builder.environment().put("LLM_MODEL", "fake-model-for-tests");
        if (ciVariable != null) {
            builder.environment().put(ciVariable, "true");
        }
        Process process = builder.start();

        assertThat(process.waitFor(60, TimeUnit.SECONDS)).isTrue();
        return process.exitValue();
    }
}
