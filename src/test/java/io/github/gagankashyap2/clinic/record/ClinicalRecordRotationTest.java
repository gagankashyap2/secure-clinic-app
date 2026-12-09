package io.github.gagankashyap2.clinic.record;

import static io.github.gagankashyap2.clinic.record.ClinicalFixtures.bearer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.gagankashyap2.clinic.TestClinicalCrypto;
import io.github.gagankashyap2.clinic.TestDatabase;
import io.github.gagankashyap2.clinic.TestTokens;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.assertj.MockMvcTester;

/** Rotation from key version 1 to the active version 2. */
// Pinned: log levels set by another test class otherwise carry over within the same JVM.
@SpringBootTest(properties = "logging.level.org.springframework.web=INFO")
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class ClinicalRecordRotationTest {

    @Autowired
    private MockMvcTester mvc;

    @Autowired
    private JdbcClient sql;

    @Autowired
    private NoteRepository notes;

    @Autowired
    private PrescriptionRepository prescriptions;

    @Autowired
    private ClinicalRecordRotationService rotation;

    private final ClinicalRecordCrypto versionOne = new ClinicalRecordCrypto(
            new EnvironmentKeyProvider(1, TestClinicalCrypto.keyBytes()), new SecureRandom());
    private final ClinicalRecordCrypto versionTwoOnly = new ClinicalRecordCrypto(
            new EnvironmentKeyProvider(2, Map.of(2, TestClinicalCrypto.keyBytes().get(2))), new SecureRandom());
    private final UUID doctor = UUID.randomUUID();
    private final UUID patient = UUID.randomUUID();
    private UUID appointment;

    @Value("${spring.datasource.url}")
    private String url;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        TestTokens.register(registry);
        TestDatabase.registerNew(registry);
        TestClinicalCrypto.registerVersionTwo(registry);
    }

    @BeforeEach
    void clearTables() {
        TestDatabase.owner(url).sql("truncate notes, prescriptions, attachments, booking, slot, break_glass").update();
        appointment = ClinicalFixtures.appointment(sql, doctor, patient, "ACCEPTED");
    }

    // US-07: old records still decrypt after rotation.

    @Test
    void oldRecordsOfBothTypesMoveToTheNewKeyWithTheirFieldsUnchanged() {
        UUID note = oldNote(UUID.randomUUID());
        UUID prescription = oldPrescription(UUID.randomUUID());
        List<String> noteFields = columns("notes", "content_nonce, content_ciphertext");
        List<String> prescriptionFields = columns("prescriptions", "medication_nonce, medication_ciphertext, "
                + "dose_nonce, dose_ciphertext, instructions_nonce, instructions_ciphertext");

        assertRotation(2, 0);

        assertThat(columns("notes", "content_nonce, content_ciphertext")).isEqualTo(noteFields);
        assertThat(columns("prescriptions", "medication_nonce, medication_ciphertext, "
                + "dose_nonce, dose_ciphertext, instructions_nonce, instructions_ciphertext"))
                .isEqualTo(prescriptionFields);
        Note rotatedNote = notes.findById(note).orElseThrow();
        assertThat(versionTwoOnly.decrypt(RecordType.NOTE, note, patient, rotatedNote.envelope()))
                .containsEntry("content", "synthetic-old-note");
        Prescription rotated = prescriptions.findById(prescription).orElseThrow();
        assertThat(versionTwoOnly.decrypt(RecordType.PRESCRIPTION, prescription, patient, rotated.envelope()))
                .containsEntry("medication", "synthetic-old-medication");
        assertThat(mvc.get().uri("/api/notes/" + note)
                .header(HttpHeaders.AUTHORIZATION, bearer(patient, "PATIENT")))
                .hasStatusOk().bodyJson().extractingPath("$.content").isEqualTo("synthetic-old-note");
        assertThat(mvc.get().uri("/api/prescriptions/" + prescription)
                .header(HttpHeaders.AUTHORIZATION, bearer(patient, "PATIENT")))
                .hasStatusOk().bodyJson().extractingPath("$.dose").isEqualTo("synthetic-old-dose");
        assertRotation(0, 0);
    }

    @Test
    void theReasonOfAnEmergencyReadIsRotatedToo() throws Exception {
        UUID id = UUID.randomUUID();
        var envelope = versionOne.encrypt(RecordType.BREAK_GLASS, id, patient,
                Map.of("reason", "synthetic-old-reason"));
        sql.sql("insert into break_glass values (:id, :patient, :admin, now(), 1, :dekNonce, :dek, :nonce, :text)")
                .param("id", id)
                .param("patient", patient)
                .param("admin", UUID.randomUUID())
                .param("dekNonce", envelope.wrappedDek().nonce())
                .param("dek", envelope.wrappedDek().ciphertext())
                .param("nonce", envelope.fields().get("reason").nonce())
                .param("text", envelope.fields().get("reason").ciphertext())
                .update();
        List<String> reason = columns("break_glass", "reason_nonce, reason_ciphertext");

        assertRotation(1, 0);

        assertThat(keyVersion("break_glass", id)).isEqualTo(2);
        assertThat(columns("break_glass", "reason_nonce, reason_ciphertext")).isEqualTo(reason);
        assertThat(mvc.get().uri("/api/break-glass")
                .header(HttpHeaders.AUTHORIZATION, bearer(patient, "PATIENT")))
                .hasStatusOk().bodyJson().extractingPath("$[0].reason").isEqualTo("synthetic-old-reason");
    }

    // A rotation that kept returning to the bad rows would never finish.
    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void badRowsAreCountedAndNeverStopTheRest() {
        // More unreadable rows than one batch, all ordered before the good one.
        int bad = ClinicalRecordRotationService.BATCH_SIZE + 5;
        for (int i = 1; i <= bad; i++) {
            damage("notes", oldNote(new UUID(0, i)));
            damage("prescriptions", oldPrescription(new UUID(0, i)));
        }
        UUID note = oldNote(new UUID(Long.MAX_VALUE, 1));
        UUID prescription = oldPrescription(new UUID(Long.MAX_VALUE, 1));

        assertRotation(2, 2 * bad);

        assertThat(keyVersion("notes", note)).isEqualTo(2);
        assertThat(keyVersion("prescriptions", prescription)).isEqualTo(2);
        assertRotation(0, 2 * bad);
    }

    @Test
    void eachBatchCommitsOnItsOwn() {
        for (int i = 1; i <= ClinicalRecordRotationService.BATCH_SIZE + 1; i++) {
            oldNote(new UUID(0, i));
        }
        JdbcClient owner = TestDatabase.owner(url);
        owner.sql("create function refuse_update() returns trigger language plpgsql "
                + "as 'begin raise exception ''refused''; end'").update();
        owner.sql("create trigger refuse_update before update on notes for each row when (old.id = '"
                + new UUID(0, ClinicalRecordRotationService.BATCH_SIZE + 1) + "') execute function refuse_update()")
                .update();
        try {
            assertThatThrownBy(rotation::rotate).hasMessageContaining("refused");

            assertThat(sql.sql("select count(*) from notes where key_version = 2").query(Integer.class).single())
                    .isEqualTo(ClinicalRecordRotationService.BATCH_SIZE);
        } finally {
            owner.sql("drop function refuse_update() cascade").update();
        }
    }

    private void assertRotation(int rotated, int failed) {
        assertThat(mvc.post().uri("/api/admin/clinical-records/rotate")
                .header(HttpHeaders.AUTHORIZATION, bearer(UUID.randomUUID(), "ADMIN")))
                .hasStatusOk()
                .bodyJson()
                .isStrictlyEqualTo("{\"rotated\":" + rotated + ",\"failed\":" + failed + "}");
    }

    private UUID oldNote(UUID id) {
        var envelope = versionOne.encrypt(RecordType.NOTE, id, patient, Map.of("content", "synthetic-old-note"));
        notes.saveAndFlush(new Note(id, patient, doctor, appointment, UUID.randomUUID(), Instant.now(), envelope));
        return id;
    }

    private UUID oldPrescription(UUID id) {
        var envelope = versionOne.encrypt(RecordType.PRESCRIPTION, id, patient, Map.of(
                "medication", "synthetic-old-medication", "dose", "synthetic-old-dose",
                "instructions", "synthetic-old-instructions"));
        prescriptions.saveAndFlush(
                new Prescription(id, patient, doctor, appointment, UUID.randomUUID(), Instant.now(), envelope));
        return id;
    }

    private void damage(String table, UUID id) {
        TestDatabase.owner(url).sql("update " + table + " set wrapped_dek_ciphertext = set_byte(wrapped_dek_ciphertext, 0, "
                        + "get_byte(wrapped_dek_ciphertext, 0) # 1) where id = :id")
                .param("id", id)
                .update();
    }

    private List<String> columns(String table, String columns) {
        List<String> values = new ArrayList<>();
        Map<String, Object> row = sql.sql("select " + columns + " from " + table).query().singleRow();
        row.forEach((column, value) -> values.add(column + "=" + HexFormat.of().formatHex((byte[]) value)));
        return values;
    }

    private int keyVersion(String table, UUID id) {
        return sql.sql("select key_version from " + table + " where id = :id")
                .param("id", id)
                .query(Integer.class)
                .single();
    }
}
