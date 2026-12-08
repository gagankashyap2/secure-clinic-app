package io.github.gagankashyap2.clinic.record;

import static io.github.gagankashyap2.clinic.record.ClinicalFixtures.bearer;
import static io.github.gagankashyap2.clinic.record.ClinicalFixtures.noteRequest;
import static io.github.gagankashyap2.clinic.record.ClinicalFixtures.prescriptionRequest;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.gagankashyap2.clinic.TestClinicalCrypto;
import io.github.gagankashyap2.clinic.TestDatabase;
import io.github.gagankashyap2.clinic.TestTokens;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.assertj.MvcTestResult;
import tools.jackson.databind.JsonNode;

/** US-10: what is recorded, that access fails without a record, and that entries hold no clinical data. */
// Pinned: log levels set by another test class otherwise carry over within the same JVM.
@SpringBootTest(properties = "logging.level.org.springframework.web=INFO")
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class AuditTrailTest extends AccessTestBase {

    @Autowired
    private NoteRepository notes;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        TestTokens.register(registry);
        TestDatabase.registerNew(registry);
        TestClinicalCrypto.registerVersionTwo(registry);
    }

    @AfterEach
    void repair() throws IOException {
        owner().sql("alter table audit_log drop constraint if exists refuse_all").update();
        owner().sql("drop function if exists refuse_commit() cascade").update();
        owner().sql("alter table notes drop constraint if exists refuse_notes").update();
        Files.deleteIfExists(temporaryHead());
    }

    // US-10: reads, writes, consent changes are recorded.

    @Test
    void everyClinicalAccessAndConsentChangeIsRecorded() {
        UUID noteKey = UUID.randomUUID();
        String noteBody = noteRequest(patient, appointment, "synthetic");
        UUID note = created(post(doctor, "DOCTOR", "/api/notes", noteKey, noteBody));
        assertThat(post(doctor, "DOCTOR", "/api/notes", noteKey, noteBody)).hasStatus(201);
        UUID prescriptionKey = UUID.randomUUID();
        String prescriptionBody = prescriptionRequest(patient, appointment, "m", "d", "i");
        UUID prescription = created(post(doctor, "DOCTOR", "/api/prescriptions", prescriptionKey, prescriptionBody));
        assertThat(post(doctor, "DOCTOR", "/api/prescriptions", prescriptionKey, prescriptionBody)).hasStatus(201);
        for (String path : List.of("/api/notes", "/api/notes/" + note, "/api/prescriptions",
                "/api/prescriptions/" + prescription)) {
            assertThat(get(patient, "PATIENT", path)).hasStatusOk();
        }
        assertThat(grant(doctor)).hasStatus(204);
        for (String path : doctorReads(note, prescription)) {
            assertThat(get(doctor, "DOCTOR", path)).hasStatusOk();
        }
        assertThat(revoke(doctor)).hasStatus(204);

        assertThat(entries()).containsExactly(
                byDoctor("NOTE_WRITE", note, null),
                byDoctor("NOTE_WRITE", note, "REPLAY"),
                byDoctor("PRESCRIPTION_WRITE", prescription, null),
                byDoctor("PRESCRIPTION_WRITE", prescription, "REPLAY"),
                byPatient("NOTE_LIST", null),
                byPatient("NOTE_READ", note),
                byPatient("PRESCRIPTION_LIST", null),
                byPatient("PRESCRIPTION_READ", prescription),
                byPatient("CONSENT_GRANT", doctor),
                byDoctor("NOTE_LIST", null, null),
                byDoctor("NOTE_READ", note, null),
                byDoctor("PRESCRIPTION_LIST", null, null),
                byDoctor("PRESCRIPTION_READ", prescription, null),
                byPatient("CONSENT_REVOKE", doctor));
        assertThat(head()).isEqualTo(newestEntryAsHead());
    }

    @Test
    void keyRotationIsRecordedWithTheCountOfEachBatch() {
        var versionOne = new ClinicalRecordCrypto(
                new EnvironmentKeyProvider(1, TestClinicalCrypto.keyBytes()), new SecureRandom());
        for (int i = 0; i < 2; i++) {
            UUID id = UUID.randomUUID();
            notes.saveAndFlush(new Note(id, patient, doctor, appointment, UUID.randomUUID(), Instant.now(),
                    versionOne.encrypt(RecordType.NOTE, id, patient, Map.of("content", "synthetic"))));
        }

        assertThat(post(admin, "ADMIN", "/api/admin/clinical-records/rotate", UUID.randomUUID(), "")).hasStatusOk();

        assertThat(entries()).containsExactly(
                new Entry(admin, "ADMIN", "KEY_ROTATION", "ALLOWED", null, null, "STARTED", 1),
                new Entry(admin, "ADMIN", "KEY_ROTATION", "ALLOWED", null, null, "NOTE", 2));
        // Entries of one request share a correlation id.
        assertThat(sql.sql("select count(distinct correlation_id) from audit_log").query(Long.class).single())
                .isEqualTo(1);
    }

    // US-10: denials are recorded.

    @Test
    void everyKindOfDenialIsRecorded() {
        UUID note = UUID.randomUUID();
        UUID unknown = UUID.randomUUID();
        String ofPatient = "/api/doctor/patients/" + patient;

        assertThat(get(admin, "ADMIN", "/api/notes/" + note)).hasStatus(403);
        assertThat(get(admin, "ADMIN", ofPatient + "/prescriptions")).hasStatus(403);
        assertThat(get(doctor, "DOCTOR", ofPatient + "/notes/" + note)).hasStatus(403);
        assertThat(get(doctor, "DOCTOR", ofPatient + "/prescriptions")).hasStatus(403);
        assertThat(get(patient, "PATIENT", "/api/notes/" + note)).hasStatus(404);
        assertThat(get(patient, "PATIENT", "/api/prescriptions/" + note)).hasStatus(404);
        assertThat(post(doctor, "DOCTOR", "/api/notes", UUID.randomUUID(),
                noteRequest(patient, unknown, "synthetic"))).hasStatus(404);
        assertThat(post(doctor, "DOCTOR", "/api/prescriptions", UUID.randomUUID(),
                prescriptionRequest(patient, unknown, "m", "d", "i"))).hasStatus(404);
        assertThat(mvc.get().uri("/api/notes").header(HttpHeaders.AUTHORIZATION, "Bearer " + TestTokens.sign(
                TestTokens.claims(patient, "PATIENT").subject("not-a-user-id").build()))).hasStatus(403);
        assertThat(get(patient, "UNMAPPED", "/api/anything-else")).hasStatus(403);
        assertThat(mvc.post().uri("/not-the-api")).hasStatus(403);

        assertThat(entries()).containsExactly(
                denied(admin, "ADMIN", "NOTE_READ", null, note, "ROLE"),
                denied(admin, "ADMIN", "PRESCRIPTION_LIST", patient, null, "ROLE"),
                denied(doctor, "DOCTOR", "NOTE_READ", patient, note, "NO_CONSENT"),
                denied(doctor, "DOCTOR", "PRESCRIPTION_LIST", patient, null, "NO_CONSENT"),
                denied(patient, "PATIENT", "NOTE_READ", patient, note, "NO_RECORD"),
                denied(patient, "PATIENT", "PRESCRIPTION_READ", patient, note, "NO_RECORD"),
                denied(doctor, "DOCTOR", "NOTE_WRITE", patient, unknown, "NO_APPOINTMENT"),
                denied(doctor, "DOCTOR", "PRESCRIPTION_WRITE", patient, unknown, "NO_APPOINTMENT"),
                denied(null, "PATIENT", "REQUEST", null, null, "IDENTITY"),
                denied(patient, null, "REQUEST", null, null, "ROLE"),
                denied(null, null, "REQUEST", null, null, "CSRF"));
    }

    @Test
    void aRepeatedDenialIsWrittenOnceUntilItsMinuteEnds() {
        for (int i = 0; i < 5; i++) {
            assertThat(get(doctor, "DOCTOR", "/api/doctor/patients/" + patient + "/notes")).hasStatus(403);
        }

        assertThat(entries()).containsExactly(denied(doctor, "DOCTOR", "NOTE_LIST", patient, null, "NO_CONSENT"));
    }

    // US-10: clinical access fails if the audit entry cannot be written.

    /** The audit entry flushes the record first, and a refused insert must still answer as it did at commit. */
    @Test
    void aRecordTheDatabaseRefusesIsAConflict() {
        owner().sql("alter table notes add constraint refuse_notes check (false) not valid").update();

        assertThat(postNote("refused-marker")).hasStatus(409).bodyJson()
                .extractingPath("$.detail").isEqualTo("Conflicting request");

        assertThat(count("notes")).isZero();
        assertThat(entries()).isEmpty();
    }

    @Test
    void aChangeThatDoesNotCommitLeavesNoEntry() {
        assertThat(grant(UUID.randomUUID())).hasStatus(204);
        List<Entry> before = entries();
        String anchored = head();
        // Fails at commit, after the entry has been inserted: both must go, as they share the transaction.
        owner().sql("create function refuse_commit() returns trigger language plpgsql "
                + "as $$ begin raise exception 'synthetic failure'; end $$").update();
        owner().sql("create constraint trigger refuse_commit after insert on consent deferrable initially deferred "
                + "for each row execute function refuse_commit()").update();

        assertThat(grant(doctor)).hasFailed();

        assertThat(entries()).isEqualTo(before);
        assertThat(head()).isEqualTo(anchored);
        assertThat(count("consent")).isEqualTo(1);
    }

    @Test
    void nothingIsReturnedOrChangedWhenTheEntryCannotBeInserted() {
        UUID note = created(postNote("unrecorded-marker"));
        UUID prescription = created(postPrescription("unrecorded-marker"));
        assertThat(grant(doctor)).hasStatus(204);
        long before = entries().size();
        owner().sql("alter table audit_log add constraint refuse_all check (false) not valid").update();

        for (String path : doctorReads(note, prescription)) {
            assertUnavailable(get(doctor, "DOCTOR", path));
        }
        for (String path : List.of("/api/notes", "/api/notes/" + note, "/api/prescriptions",
                "/api/prescriptions/" + prescription)) {
            assertUnavailable(get(patient, "PATIENT", path));
        }
        assertUnavailable(postNote("unrecorded-marker"));
        assertUnavailable(postPrescription("unrecorded-marker"));
        assertUnavailable(grant(UUID.randomUUID()));
        assertUnavailable(revoke(doctor));
        assertUnavailable(breakGlass("synthetic emergency"));
        assertUnavailable(post(admin, "ADMIN", "/api/admin/clinical-records/rotate", UUID.randomUUID(), ""));

        assertThat(count("notes")).isEqualTo(1);
        assertThat(count("prescriptions")).isEqualTo(1);
        assertThat(count("break_glass")).isZero();
        assertThat(sql.sql("select doctor_id from consent").query(UUID.class).list()).containsExactly(doctor);
        assertThat(entries()).hasSize((int) before);
    }

    @Test
    void nothingIsReturnedWhenTheHeadCannotBeAdvanced() throws IOException {
        UUID note = created(postNote("unanchored-marker"));
        UUID prescription = created(postPrescription("unanchored-marker"));
        assertThat(grant(doctor)).hasStatus(204);
        // The head is written through this file, so a directory in its place stops every advance.
        Files.createDirectory(temporaryHead());

        for (String path : doctorReads(note, prescription)) {
            assertUnavailable(get(doctor, "DOCTOR", path));
        }
        assertUnavailable(get(patient, "PATIENT", "/api/notes/" + note));
        assertUnavailable(breakGlass("synthetic emergency"));

        // The log is ahead of the head: normal after a stop between commit and head write.
        Files.delete(temporaryHead());
        assertThat(head()).isNotEqualTo(newestEntryAsHead());
        assertThat(get(admin, "ADMIN", "/api/admin/audit/verify")).bodyJson()
                .extractingPath("$.valid").isEqualTo(true);
        assertThat(get(patient, "PATIENT", "/api/notes/" + note)).hasStatusOk();
        assertThat(head()).isEqualTo(newestEntryAsHead());
    }

    @Test
    void aMissingOrUnreadableHeadStopsClinicalAccessButNotRefusals() throws IOException {
        UUID note = created(postNote("headless-marker"));
        String saved = head();

        Files.delete(headFile());
        assertUnavailable(get(patient, "PATIENT", "/api/notes/" + note));
        assertUnavailable(postNote("headless-marker"));
        assertThat(headFile()).doesNotExist();
        // A refusal is still a refusal.
        assertThat(get(doctor, "DOCTOR", "/api/doctor/patients/" + patient + "/notes")).hasStatus(403);
        assertThat(get(admin, "ADMIN", "/api/notes")).hasStatus(403);

        Files.writeString(headFile(), "garbage");
        assertUnavailable(get(patient, "PATIENT", "/api/notes/" + note));
        Files.writeString(headFile(), saved);
        assertThat(get(patient, "PATIENT", "/api/notes/" + note)).hasStatusOk();
        assertThat(count("notes")).isEqualTo(1);
    }

    /** Entries cut from the end are noticed by the next access, which therefore does not cover them up. */
    @Test
    void afterEntriesAreCutOffNothingMoreIsAppended() {
        UUID note = created(postNote("truncated-marker"));
        assertThat(get(patient, "PATIENT", "/api/notes/" + note)).hasStatusOk();
        owner().sql("delete from audit_log where sequence = 2").update();

        assertUnavailable(get(patient, "PATIENT", "/api/notes/" + note));
        assertUnavailable(get(patient, "PATIENT", "/api/notes/" + note));

        assertThat(entries()).hasSize(1);
        assertThat(get(admin, "ADMIN", "/api/admin/audit/verify")).bodyJson()
                .isLenientlyEqualTo("{\"valid\":false,\"problem\":\"TRUNCATED\",\"sequence\":2}");
    }

    @Test
    void aBusyAuditLockMakesAccessUnavailable() throws Exception {
        UUID note = created(postNote("locked-marker"));
        try (Connection holder = TestDatabase.ownerDataSource(url).getConnection();
                Statement statement = holder.createStatement()) {
            holder.setAutoCommit(false);
            statement.execute("select pg_advisory_xact_lock(1129072969, 1)");

            assertUnavailable(get(patient, "PATIENT", "/api/notes/" + note));
            holder.rollback();
        }
    }

    // US-10: audit entries contain no clinical data.

    @Test
    void entriesHoldNoClinicalTextReasonOrPath() {
        UUID note = created(postNote("secret-note-marker"));
        UUID prescription = created(postPrescription("secret-medication-marker"));
        assertThat(grant(doctor)).hasStatus(204);
        for (String path : doctorReads(note, prescription)) {
            assertThat(get(doctor, "DOCTOR", path)).hasStatusOk();
        }
        assertThat(breakGlass("secret-reason-marker")).hasStatusOk();
        assertThat(get(admin, "ADMIN", "/api/notes/secret-path-marker?secret-query-marker=1")).hasStatus(403);
        assertThat(get(admin, "ADMIN", "/api/secret-route-marker")).hasStatus(403);

        List<String> rows = sql.sql("select to_jsonb(a)::text from audit_log a").query(String.class).list();
        assertThat(rows).hasSizeGreaterThan(7).allSatisfy(row -> assertThat(row).doesNotContain("secret", "/api"));
        // Nor does the table of reasons hold the reason itself.
        Map<String, Object> reason = sql.sql("select * from break_glass").query().singleRow();
        assertThat(reason.values()).allSatisfy(value -> assertThat(value instanceof byte[] bytes
                ? new String(bytes, java.nio.charset.StandardCharsets.ISO_8859_1)
                : String.valueOf(value)).doesNotContain("secret-reason-marker"));
    }

    // Limits count characters, and a new record may be large enough to escape all of them.

    @Test
    void theLongestTextsAreAcceptedEvenWhenEveryCharacterIsEscaped() {
        // One character outside the basic plane: two UTF-16 units, twelve bytes when escaped.
        String escaped = "\\ud83d\\ude00";

        UUID note = created(postNote(escaped.repeat(4000)));
        assertThat(post(doctor, "DOCTOR", "/api/prescriptions", UUID.randomUUID(), prescriptionRequest(patient,
                appointment, escaped.repeat(200), escaped.repeat(200), escaped.repeat(2000)))).hasStatus(201);
        MvcTestResult read = get(patient, "PATIENT", "/api/notes/" + note);
        assertThat(read).hasStatusOk();
        JsonNode stored = JSON.readTree(read.getResponse().getContentAsByteArray());
        assertThat(stored.get("content").asString()).isEqualTo("😀".repeat(4000));

        assertThat(postNote(escaped.repeat(4001))).hasStatus(400);
        assertThat(postPrescription(escaped.repeat(201))).hasStatus(400);
    }

    @Test
    void onlyNewRecordsMayExceed16Kilobytes() {
        String body = noteRequest(patient, appointment, "synthetic");
        String largest = body + " ".repeat(64 * 1024 - body.length());

        for (String path : List.of("/api/notes", "/api/prescriptions")) {
            assertThat(post(doctor, "DOCTOR", path, UUID.randomUUID(), largest + " ")).hasStatus(413);
        }
        assertThat(post(doctor, "DOCTOR", "/api/notes", UUID.randomUUID(), largest)).hasStatus(201);
        assertThat(post(admin, "ADMIN", "/api/admin/patients/" + patient + "/break-glass", UUID.randomUUID(),
                "{\"reason\":\"synthetic emergency\"}" + " ".repeat(16 * 1024))).hasStatus(413);
        assertThat(mvc.get().uri("/api/notes").header(HttpHeaders.AUTHORIZATION, bearer(patient, "PATIENT"))
                .content(" ".repeat(16 * 1024 + 1))).hasStatus(413);
    }

    private Entry byDoctor(String action, UUID record, String code) {
        return new Entry(doctor, "DOCTOR", action, "ALLOWED", patient, record, code, 1);
    }

    private Entry byPatient(String action, UUID target) {
        return new Entry(patient, "PATIENT", action, "ALLOWED", patient, target, null, 1);
    }

    private static Entry denied(UUID actor, String role, String action, UUID patient, UUID target, String code) {
        return new Entry(actor, role, action, "DENIED", patient, target, code, 1);
    }

    private long count(String table) {
        return sql.sql("select count(*) from " + table).query(Long.class).single();
    }

    private Path temporaryHead() {
        return headFile().resolveSibling("head.tmp");
    }

    private static void assertUnavailable(MvcTestResult result) {
        assertThat(result).hasStatus(503).bodyJson().extractingPath("$.detail").isEqualTo("Audit log unavailable");
        assertThat(result).bodyText().doesNotContain("-marker", "\"content\"", "\"medication\"");
    }
}
