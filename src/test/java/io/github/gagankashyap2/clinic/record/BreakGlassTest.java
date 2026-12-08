package io.github.gagankashyap2.clinic.record;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.gagankashyap2.clinic.TestClinicalCrypto;
import io.github.gagankashyap2.clinic.TestDatabase;
import io.github.gagankashyap2.clinic.TestTokens;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.assertj.MvcTestResult;
import tools.jackson.databind.JsonNode;

/** US-11: an administrator's emergency read with a stated reason. */
// Pinned: log levels set by another test class otherwise carry over within the same JVM.
@SpringBootTest(properties = "logging.level.org.springframework.web=INFO")
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class BreakGlassTest extends AccessTestBase {

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        TestTokens.register(registry);
        TestDatabase.registerNew(registry);
        TestClinicalCrypto.register(registry);
    }

    // US-11: the normal clinical endpoints still return 403 to an admin.

    @Test
    void theNormalClinicalRoutesStayClosedToAdmins() {
        UUID note = created(postNote("closed-marker"));
        UUID prescription = created(postPrescription("closed-marker"));
        // Not even with a grant to the admin's id, or after an emergency read.
        assertThat(grant(admin)).hasStatus(204);
        assertThat(breakGlass("synthetic emergency")).hasStatusOk();

        for (String path : doctorReads(note, prescription)) {
            assertThat(get(admin, "ADMIN", path)).hasStatus(403).bodyText().doesNotContain("closed-marker");
        }
        for (String path : List.of("/api/notes", "/api/notes/" + note, "/api/prescriptions",
                "/api/prescriptions/" + prescription)) {
            assertThat(get(patient, "ADMIN", path)).hasStatus(403).bodyText().doesNotContain("closed-marker");
        }
    }

    // US-11: a request without a reason is rejected.

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"reason\":null}", "{\"reason\":\"\"}", "{\"reason\":\"             \"}",
        "{\"reason\":\"too short\"}", "{\"reason\":\"   padded      \"}", "{\"reason\":\"synthetic \\ud800 text\"}",
        "", "null", "{\"reason\": marker}"})
    void aRequestWithoutAUsableReasonReturnsNothing(String body) {
        assertThat(postNote("reasonless-marker")).hasStatus(201);
        assertRejected(post(admin, "ADMIN", "/api/admin/patients/" + patient + "/break-glass", UUID.randomUUID(),
                body));
    }

    @Test
    void theReasonLengthCountsCharacters() {
        assertThat(postNote("reasonless-marker")).hasStatus(201);
        assertRejected(breakGlass("x".repeat(501)));
        assertRejected(breakGlass("😀".repeat(9)));

        assertThat(breakGlass("0123456789")).hasStatusOk();
        assertThat(breakGlass("😀".repeat(500))).hasStatusOk();
    }

    // US-11: the access is audited and visible to the patient.

    @Test
    void anEmergencyReadIsAuditedAndListedToThePatient() throws Exception {
        UUID note = created(postNote("emergency-note-marker"));
        created(postPrescription("emergency-medication-marker"));

        MvcTestResult read = breakGlass("emergency-reason-marker");

        assertThat(read).hasStatusOk().bodyText()
                .contains("emergency-note-marker", "emergency-medication-marker");
        JsonNode response = JSON.readTree(read.getResponse().getContentAsByteArray());
        UUID access = UUID.fromString(response.get("id").asString());
        assertThat(response.get("notes").get(0).get("id").asString()).isEqualTo(note.toString());
        Map<String, Object> stored = sql.sql("select * from break_glass").query().singleRow();
        MessageDigest digest = digest();
        digest.update((byte[]) stored.get("reason_nonce"));
        digest.update((byte[]) stored.get("reason_ciphertext"));
        assertThat(entries()).last().isEqualTo(new Entry(admin, "ADMIN", "BREAK_GLASS", "ALLOWED", patient, access,
                HexFormat.of().formatHex(digest.digest()), 1));
        assertThat(head()).isEqualTo(newestEntryAsHead());

        assertThat(get(patient, "PATIENT", "/api/break-glass")).hasStatusOk().bodyJson()
                .isLenientlyEqualTo("[{\"id\":\"" + access + "\",\"adminId\":\"" + admin
                        + "\",\"reason\":\"emergency-reason-marker\"}]");
        assertThat(get(UUID.randomUUID(), "PATIENT", "/api/break-glass")).hasStatusOk().bodyText().isEqualTo("[]");
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "update break_glass set reason_ciphertext = set_byte(reason_ciphertext, 0, "
                + "get_byte(reason_ciphertext, 0) # 1)",
        "update break_glass set patient_id = gen_random_uuid()",
        "delete from break_glass"})
    void verifyNoticesAChangedOrRemovedReason(String tampering) {
        assertThat(breakGlass("synthetic emergency")).hasStatusOk();
        assertThat(get(admin, "ADMIN", "/api/admin/audit/verify")).bodyJson()
                .extractingPath("$.valid").isEqualTo(true);

        owner().sql(tampering).update();

        assertThat(get(admin, "ADMIN", "/api/admin/audit/verify")).bodyJson()
                .isLenientlyEqualTo("{\"valid\":false,\"problem\":\"REASON_ALTERED\",\"sequence\":1}");
    }

    /** What the patient is shown beside the reason must be what the entry says. */
    @ParameterizedTest
    @ValueSource(strings = {
        "update break_glass set admin_id = gen_random_uuid()",
        "update break_glass set created_at = created_at - interval '1 day'"})
    void verifyNoticesAChangedAdminOrTime(String tampering) {
        assertThat(breakGlass("synthetic emergency")).hasStatusOk();

        owner().sql(tampering).update();

        assertThat(get(admin, "ADMIN", "/api/admin/audit/verify")).bodyJson()
                .isLenientlyEqualTo("{\"valid\":false,\"problem\":\"ACCESS_ALTERED\",\"sequence\":1}");
    }

    @Test
    void verifyNoticesAnAccessWithoutAnEntry() {
        assertThat(breakGlass("synthetic emergency")).hasStatusOk();

        owner().sql("insert into break_glass select gen_random_uuid(), patient_id, admin_id, created_at, "
                + "key_version, wrapped_dek_nonce, wrapped_dek_ciphertext, reason_nonce, reason_ciphertext "
                + "from break_glass").update();

        assertThat(get(admin, "ADMIN", "/api/admin/audit/verify")).bodyJson()
                .isLenientlyEqualTo("{\"valid\":false,\"problem\":\"ACCESS_UNLOGGED\"}");
    }

    private void assertRejected(MvcTestResult result) {
        assertThat(result).hasStatus(400).bodyText().contains("\"Invalid request\"")
                .doesNotContain("reasonless-marker");
        assertThat(sql.sql("select count(*) from break_glass").query(Long.class).single()).isZero();
        assertThat(entries()).noneMatch(entry -> entry.action().equals("BREAK_GLASS"));
    }

    private static MessageDigest digest() throws NoSuchAlgorithmException {
        return MessageDigest.getInstance("SHA-256");
    }
}
