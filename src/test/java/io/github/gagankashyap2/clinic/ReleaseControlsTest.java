package io.github.gagankashyap2.clinic;

import static io.github.gagankashyap2.clinic.RepoFiles.list;
import static io.github.gagankashyap2.clinic.RepoFiles.map;
import static io.github.gagankashyap2.clinic.RepoFiles.text;
import static io.github.gagankashyap2.clinic.RepoFiles.yaml;
import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * US-15 and the Phase 7 gate: each release control is a file in the repository, and each check here
 * fails if its control is removed. They read the workflow files, the ZAP rules and the documents.
 */
class ReleaseControlsTest {

    private static final String RELEASE = ".github/workflows/release.yml";
    private static final String CI = ".github/workflows/ci.yml";
    private static final Pattern PINNED_ACTION = Pattern.compile("^[\\w.-]+/[\\w./-]+@[0-9a-f]{40}$");
    private static final Pattern DIGEST_PINNED = Pattern.compile("@sha256:[0-9a-f]{64}\\b");

    // Tag, image and SBOM

    @Test
    void onlyAVersionTagPushStartsTheReleaseAndItHoldsNoPermissionsByDefault() {
        Map<String, Object> workflow = yaml(RELEASE);

        Map<String, Object> on = map(workflow.containsKey("on") ? workflow.get("on") : workflow.get(Boolean.TRUE));
        assertThat(on.keySet()).containsExactly("push");
        Map<String, Object> push = map(on.get("push"));
        assertThat(push.keySet()).containsExactly("tags");
        assertThat(push.get("tags")).isEqualTo(List.of("v*.*.*"));

        assertThat(workflow.get("permissions")).isEqualTo(Map.of());
        Map<String, Object> job = map(map(workflow.get("jobs")).get("release"));
        assertThat(job.get("permissions")).isEqualTo(Map.of(
                "contents", "write", "packages", "write", "id-token", "write", "checks", "read"));
    }

    @Test
    void releaseUsesNoStoredSecretAndNeverTagsLatest() {
        for (String file : List.of(RELEASE, CI)) {
            assertThat(text(file)).as(file).doesNotContain("secrets.", "pull_request_target");
            assertThat(text(file).replace("ubuntu-latest", "")).as(file + " must not use latest")
                    .doesNotContainIgnoringCase("latest");
        }
        assertThat(text(RELEASE)).doesNotContain("pull_request", "workflow_dispatch", "continue-on-error");
    }

    @Test
    void releaseRefusesAnUnsafeTagBeforeBuildingAnything() {
        List<String> names = stepNames(RELEASE);
        String refusals = run(RELEASE, "Refuse unless the tag is a verified annotated tag on a green commit of main");

        assertThat(refusals)
                .contains("^v[0-9]+\\.[0-9]+\\.[0-9]+$")
                .contains("[ \"$(jq -r .object.type <<<\"$ref\")\" = tag ]")
                .contains("verification.verified")
                .contains("compare/main...$commit")
                .contains("check-runs")
                .contains("\"Build, test, and scan image\" \"ZAP baseline scan\" \"CodeQL analysis\"");
        assertThat(run(RELEASE, "Refuse if the image tag already exists in GHCR"))
                .contains("docker manifest inspect \"$IMAGE:$VERSION\"")
                .contains("*\"manifest unknown\"*")
                .contains("Could not confirm that $IMAGE:$VERSION is absent; refusing")
                .contains("exit 1");
        assertThat(run(RELEASE, "Refuse unless the changelog has this version")).contains("exit 1");

        int firstRefusal = names.indexOf("Refuse unless the tag is a verified annotated tag on a green commit of main");
        assertThat(firstRefusal).isZero();
        assertThat(names.indexOf("Refuse if the image tag already exists in GHCR"))
                .isLessThan(names.indexOf("Build and test"));
    }

    @Test
    void releaseBuildsScansPushesSignsAttestsAndPublishesInOrder() {
        List<String> names = stepNames(RELEASE);
        assertThat(names).containsSubsequence(
                "Build and test",
                "Build container image",
                "Scan container image with Trivy",
                "Push image and record its digest",
                "Write the CycloneDX SBOM of the pushed image",
                "Install cosign",
                "Sign the image digest and attest the SBOM (keyless)",
                "Verify what was just published",
                "Create the GitHub release");

        assertThat(run(RELEASE, "Build and test")).isEqualTo("./mvnw -B verify");
        Map<String, Object> trivy = with(RELEASE, "Scan container image with Trivy");
        assertThat(trivy.get("exit-code")).isEqualTo("1");
        assertThat(trivy.get("severity")).isEqualTo("CRITICAL,HIGH");
        assertThat(String.valueOf(trivy.get("scan-type"))).isEqualTo("image");

        assertThat(run(RELEASE, "Push image and record its digest"))
                .contains("docker push \"$IMAGE:$VERSION\"")
                .contains("image-digest.txt");

        Map<String, Object> sbom = with(RELEASE, "Write the CycloneDX SBOM of the pushed image");
        assertThat(sbom.get("format")).isEqualTo("cyclonedx");
        assertThat(String.valueOf(sbom.get("image-ref"))).contains("@${{ env.DIGEST }}");

        String signing = run(RELEASE, "Sign the image digest and attest the SBOM (keyless)");
        assertThat(signing)
                .contains("cosign sign --yes \"$IMAGE@$DIGEST\"")
                .contains("cosign attest --yes --type cyclonedx --predicate sbom.cdx.json \"$IMAGE@$DIGEST\"");
        assertThat(signing).doesNotContain("--key");

        String verification = run(RELEASE, "Verify what was just published");
        assertThat(verification)
                .contains("cosign verify \"$IMAGE@$DIGEST\"")
                .contains("cosign verify-attestation --type cyclonedx")
                .contains("release.yml@refs/tags/v")
                .contains("https://token.actions.githubusercontent.com");

        assertThat(run(RELEASE, "Create the GitHub release"))
                .contains("gh release create \"$TAG\" --verify-tag")
                .contains("sbom.cdx.json")
                .contains("image-digest.txt")
                .contains("release-notes.md");
    }

    @Test
    void everyActionInTheWorkflowsIsPinnedByCommitAndNothingPullsAnUnpinnedImage() {
        for (String file : List.of(RELEASE, CI)) {
            for (String uses : uses(file)) {
                assertThat(uses).as(file + " action " + uses).matches(PINNED_ACTION);
            }
        }
        assertThat(uses(RELEASE)).anyMatch(u -> u.startsWith("sigstore/cosign-installer@"));
        assertThat(uses(RELEASE)).anyMatch(u -> u.startsWith("aquasecurity/trivy-action@"));
    }

    // ZAP

    @Test
    void ciRunsAZapBaselineAfterTheSetupScriptAndAnyUnlistedAlertFails() {
        Map<String, Object> workflow = yaml(CI);
        Map<String, Object> on = map(workflow.containsKey("on") ? workflow.get("on") : workflow.get(Boolean.TRUE));
        assertThat(on.keySet()).contains("pull_request", "push");

        Map<String, Object> job = map(map(workflow.get("jobs")).get("zap-baseline"));
        assertThat(job.get("name")).isEqualTo("ZAP baseline scan");
        assertThat(job).doesNotContainKey("continue-on-error");

        List<Map<String, Object>> steps = steps(CI, "zap-baseline");
        List<String> runs = new ArrayList<>();
        for (Map<String, Object> step : steps) {
            assertThat(step).doesNotContainKey("continue-on-error");
            runs.add(String.valueOf(step.getOrDefault("run", "")));
        }
        int setup = indexOfContaining(runs, "bash scripts/setup.sh");
        int zap = indexOfContaining(runs, "zap-baseline.py");
        assertThat(setup).isNotNegative();
        assertThat(zap).isGreaterThan(setup);

        String scan = runs.get(zap);
        assertThat(scan)
                .containsPattern(DIGEST_PINNED)
                .contains("ghcr.io/zaproxy/zaproxy@sha256:")
                .contains("-t http://localhost:8080")
                .contains("-c rules.tsv")
                .contains(".zap/rules.tsv");
        assertThat(scan).as("-I would turn alerts into warnings that pass").doesNotContainPattern("\\s-I(\\s|$)");
        assertThat(scan).doesNotContain("-a ", "-j", "|| true");
    }

    @Test
    void everyZapIgnoreHasAReasonAndADate() {
        List<String> lines = text(".zap/rules.tsv").lines().toList();
        assertThat(lines).as("rules file keeps its instructions")
                .anyMatch(line -> line.startsWith("# ") && line.contains("fails the CI job"));
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            String[] columns = line.split("\t", -1);
            assertThat(columns).as("line " + (i + 1) + " is rule id, action, name").hasSize(3);
            assertThat(columns[0]).matches("\\d+");
            assertThat(columns[1]).as("only IGNORE is allowed").isEqualTo("IGNORE");
            assertThat(i).isPositive();
            assertThat(lines.get(i - 1)).as("line " + (i + 1) + " needs '# reason (YYYY-MM-DD)' above it")
                    .matches("^# \\S.{9,} \\(\\d{4}-\\d{2}-\\d{2}\\)$");
        }
    }

    // Documents

    @Test
    void readmeStartsWithTheSetupScriptAndExplainsPlainComposeIsNotEnough() {
        String readme = text("README.md");
        assertThat(readme).contains("bash scripts/setup.sh");
        assertThat(readme.indexOf("The setup script creates")).isNotNegative()
                .isLessThan(readme.indexOf("docker compose"));
        assertThat(readme).contains("plain `docker compose up` does not work on a fresh clone");
        assertThat(readme).contains("SECURITY.md#verify-a-release").contains("CHANGELOG.md");
        assertThat(text("docs/PLAN.md")).doesNotContain("runs `docker compose up`");
    }

    @Test
    void changelogAdrsThreatModelSecurityPolicyAndRunbookAreInPlace() {
        String changelog = text("CHANGELOG.md");
        assertThat(changelog).containsPattern("(?m)^## \\[1\\.0\\.0\\]$");
        assertThat(changelog).doesNotContain("[Unreleased]");
        Matcher pom = Pattern.compile("</parent>\\s*<groupId>[^<]*</groupId>\\s*<artifactId>[^<]*</artifactId>\\s*<version>([^<]+)</version>")
                .matcher(text("pom.xml"));
        assertThat(pom.find()).as("project version in pom.xml").isTrue();
        String version = pom.group(1).trim();
        assertThat(changelog).as("CHANGELOG.md needs the exact line for pom version " + version)
                .containsPattern("(?m)^## \\[" + Pattern.quote(version) + "\\]\\r?$");
        assertThat(version).isEqualTo("1.1.0");
        assertThat(text("docs/adr/0001-keycloak-authentication.md")).contains("Status: Accepted");
        assertThat(text("docs/adr/0003-trunk-based-git.md")).contains("Status: Accepted");
        assertThat(text("docs/threat-model.md"))
                .containsPattern("(?m)^\\| Tampering \\| Tampered or substituted release artifact .*cosign.* \\| 7 \\|$");

        String security = text("SECURITY.md");
        assertThat(security).contains("v1.1.x", "git tag -v v1.1.0","cosign verify ", "cosign verify-attestation --type cyclonedx",
                "--certificate-identity-regexp", "--certificate-oidc-issuer", "no `latest` tag");

        assertThat(text("docs/runbook-rollback.md")).contains("the digest of the last good release", "@sha256:", "/healthz");
        assertThat(Files.exists(RepoFiles.root().resolve("docs/runbooks/rollback.md"))).as("stale stub").isFalse();
        assertThat(text("README.md")).contains("docs/runbook-rollback.md").doesNotContain("runbooks/rollback.md");
        assertThat(text("docs/PLAN.md")).doesNotContain("runbooks/rollback.md");
    }

    private static List<String> stepNames(String file) {
        List<String> names = new ArrayList<>();
        for (Map<String, Object> step : steps(file, "release")) {
            names.add(String.valueOf(step.get("name")));
        }
        return names;
    }

    private static List<Map<String, Object>> steps(String file, String jobName) {
        Map<String, Object> job = map(map(yaml(file).get("jobs")).get(jobName));
        List<Map<String, Object>> steps = new ArrayList<>();
        for (Object step : list(job.get("steps"))) {
            steps.add(map(step));
        }
        return steps;
    }

    private static Map<String, Object> step(String file, String name) {
        return steps(file, "release").stream().filter(s -> name.equals(s.get("name"))).findFirst()
                .orElseThrow(() -> new AssertionError("No step named '" + name + "' in " + file));
    }

    private static String run(String file, String name) {
        return String.valueOf(step(file, name).get("run")).strip();
    }

    private static Map<String, Object> with(String file, String name) {
        return map(step(file, name).get("with"));
    }

    private static List<String> uses(String file) {
        List<String> uses = new ArrayList<>();
        for (Object job : map(yaml(file).get("jobs")).values()) {
            for (Object step : list(map(job).get("steps"))) {
                Object value = map(step).get("uses");
                if (value != null) {
                    uses.add(String.valueOf(value));
                }
            }
        }
        return uses;
    }

    private static int indexOfContaining(List<String> values, String fragment) {
        for (int i = 0; i < values.size(); i++) {
            if (values.get(i).contains(fragment)) {
                return i;
            }
        }
        return -1;
    }
}
