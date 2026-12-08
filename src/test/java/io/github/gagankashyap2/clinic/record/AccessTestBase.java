package io.github.gagankashyap2.clinic.record;

import static io.github.gagankashyap2.clinic.record.ClinicalFixtures.bearer;
import static io.github.gagankashyap2.clinic.record.ClinicalFixtures.noteRequest;
import static io.github.gagankashyap2.clinic.record.ClinicalFixtures.prescriptionRequest;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.gagankashyap2.clinic.TestDatabase;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;
import tools.jackson.databind.json.JsonMapper;

/** Synthetic users, requests and a look at the audit log, for the consent and audit tests. */
abstract class AccessTestBase {

    static final JsonMapper JSON = JsonMapper.builder().build();

    /** The fields of an entry that say who did what to whom. */
    record Entry(UUID actor, String role, String action, String outcome, UUID patient, UUID target, String code,
            long occurrences) {
    }

    @Autowired
    MockMvcTester mvc;

    @Autowired
    JdbcClient sql;

    @Value("${spring.datasource.url}")
    String url;

    final UUID doctor = UUID.randomUUID();
    final UUID patient = UUID.randomUUID();
    final UUID admin = UUID.randomUUID();
    UUID appointment;

    @BeforeEach
    void emptyEverything() throws IOException {
        owner().sql("truncate notes, prescriptions, attachments, booking, slot, consent, break_glass, audit_log").update();
        Files.deleteIfExists(headFile());
        appointment = ClinicalFixtures.appointment(sql, doctor, patient, "ACCEPTED");
    }

    JdbcClient owner() {
        return TestDatabase.owner(url);
    }

    Path headFile() {
        return TestDatabase.headFile(url);
    }

    String head() {
        try {
            return Files.readString(headFile(), StandardCharsets.US_ASCII);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** What the head file should hold for the newest entry. */
    String newestEntryAsHead() {
        return sql.sql("select 'v1 ' || sequence || ' ' || encode(hash, 'hex') || chr(10) from audit_log "
                        + "order by sequence desc limit 1")
                .query(String.class)
                .single();
    }

    List<Entry> entries() {
        return sql.sql("select * from audit_log order by sequence")
                .query((row, number) -> new Entry(row.getObject("actor_id", UUID.class), row.getString("actor_role"),
                        row.getString("action"), row.getString("outcome"), row.getObject("patient_id", UUID.class),
                        row.getObject("target_id", UUID.class), row.getString("code"), row.getLong("occurrences")))
                .list();
    }

    MvcTestResult get(UUID subject, String role, String path) {
        return mvc.get().uri(path).header(HttpHeaders.AUTHORIZATION, bearer(subject, role)).exchange();
    }

    MvcTestResult postNote(String content) {
        return post(doctor, "DOCTOR", "/api/notes", UUID.randomUUID(), noteRequest(patient, appointment, content));
    }

    MvcTestResult postPrescription(String medication) {
        return post(doctor, "DOCTOR", "/api/prescriptions", UUID.randomUUID(),
                prescriptionRequest(patient, appointment, medication, "synthetic", "synthetic"));
    }

    MvcTestResult post(UUID subject, String role, String path, UUID idempotencyKey, String body) {
        return mvc.post().uri(path)
                .header(HttpHeaders.AUTHORIZATION, bearer(subject, role))
                .header("Idempotency-Key", idempotencyKey)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body)
                .exchange();
    }

    MvcTestResult grant(UUID toDoctor) {
        return mvc.put().uri("/api/consents/" + toDoctor)
                .header(HttpHeaders.AUTHORIZATION, bearer(patient, "PATIENT")).exchange();
    }

    MvcTestResult revoke(UUID fromDoctor) {
        return mvc.delete().uri("/api/consents/" + fromDoctor)
                .header(HttpHeaders.AUTHORIZATION, bearer(patient, "PATIENT")).exchange();
    }

    MvcTestResult breakGlass(String reason) {
        return post(admin, "ADMIN", "/api/admin/patients/" + patient + "/break-glass", UUID.randomUUID(),
                JSON.writeValueAsString(java.util.Map.of("reason", reason)));
    }

    /** The four ways a doctor reads a patient's records. */
    List<String> doctorReads(UUID noteId, UUID prescriptionId) {
        String base = "/api/doctor/patients/" + patient;
        return List.of(base + "/notes", base + "/notes/" + noteId, base + "/prescriptions",
                base + "/prescriptions/" + prescriptionId);
    }

    static UUID created(MvcTestResult result) {
        assertThat(result).hasStatus(201);
        return UUID.fromString(JSON.readTree(result.getResponse().getContentAsByteArray()).get("id").asString());
    }

    /** Waits until each request is either held by a database lock or finished. */
    void awaitBlocked(int lockWaiters, List<Future<MvcTestResult>> requests) throws InterruptedException {
        Instant deadline = Instant.now().plusSeconds(3);
        while (Instant.now().isBefore(deadline)) {
            long blocked = owner().sql("select count(*) from pg_stat_activity "
                            + "where datname = current_database() and wait_event_type = 'Lock'")
                    .query(Long.class)
                    .single();
            if (blocked + requests.stream().filter(Future::isDone).count() >= lockWaiters) {
                return;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("Requests neither blocked nor finished");
    }
}
