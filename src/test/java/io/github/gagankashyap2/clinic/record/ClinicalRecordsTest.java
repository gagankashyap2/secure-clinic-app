package io.github.gagankashyap2.clinic.record;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.gagankashyap2.clinic.TestClinicalCrypto;
import io.github.gagankashyap2.clinic.TestDatabase;
import io.github.gagankashyap2.clinic.TestTokens;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.sql.Timestamp;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(properties = {
    "logging.level.web=TRACE",
    "logging.level.org.springframework.web=TRACE",
    "logging.level.org.apache.coyote.http11=INFO"
})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@ExtendWith(OutputCaptureExtension.class)
class ClinicalRecordsTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Autowired
    private MockMvcTester mvc;

    @Autowired
    private JdbcClient sql;

    @Autowired
    private NoteRepository notes;

    @Autowired
    private ClinicalRecordRotationService rotation;

    private int nextSlot;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        TestTokens.register(registry);
        TestDatabase.register(registry);
        TestClinicalCrypto.registerVersionTwo(registry);
    }

    @BeforeEach
    void clearTables() {
        sql.sql("truncate notes, prescriptions, booking, slot").update();
        nextSlot = 0;
    }

    @Test
    void acceptedAppointmentWritesEncryptedNoteAndPrescriptionVisibleOnlyToTheirPatient() throws Exception {
        UUID doctor = UUID.randomUUID();
        UUID patient = UUID.randomUUID();
        UUID otherPatient = UUID.randomUUID();
        UUID appointment = appointment(doctor, patient, "ACCEPTED");
        String noteText = "synthetic-clinical-note-marker";
        String medication = "synthetic-medication-marker";
        String dose = "synthetic-dose-marker";
        String instructions = "synthetic-instructions-marker";

        MvcTestResult createdNote = post(doctor, "DOCTOR", "/api/notes",
                noteRequest(patient, appointment, noteText));
        MvcTestResult createdPrescription = post(doctor, "DOCTOR", "/api/prescriptions",
                prescriptionRequest(patient, appointment, medication, dose, instructions));
        assertThat(createdNote).hasStatus(201);
        assertThat(createdPrescription).hasStatus(201);
        assertThat(createdNote.getResponse().getContentAsString())
                .doesNotContain(noteText, patient.toString(), doctor.toString());

        UUID noteId = responseId(createdNote);
        UUID prescriptionId = responseId(createdPrescription);
        byte[] storedNote = sql.sql("select content_ciphertext from notes where id = :id")
                .param("id", noteId)
                .query(byte[].class)
                .single();
        byte[] storedMedication = sql.sql("select medication_ciphertext from prescriptions where id = :id")
                .param("id", prescriptionId)
                .query(byte[].class)
                .single();
        byte[] storedDose = sql.sql("select dose_ciphertext from prescriptions where id = :id")
                .param("id", prescriptionId)
                .query(byte[].class)
                .single();
        byte[] storedInstructions = sql.sql("select instructions_ciphertext from prescriptions where id = :id")
                .param("id", prescriptionId)
                .query(byte[].class)
                .single();
        assertThat(new String(storedNote, StandardCharsets.UTF_8)).doesNotContain(noteText);
        assertThat(new String(storedMedication, StandardCharsets.UTF_8)).doesNotContain(medication);
        assertThat(new String(storedDose, StandardCharsets.UTF_8)).doesNotContain(dose);
        assertThat(new String(storedInstructions, StandardCharsets.UTF_8)).doesNotContain(instructions);
        assertThat(keyVersion("notes", noteId)).isEqualTo(2);
        assertThat(keyVersion("prescriptions", prescriptionId)).isEqualTo(2);

        assertThat(get(patient, "PATIENT", "/api/notes/" + noteId))
                .hasStatusOk()
                .bodyJson()
                .extractingPath("$.content")
                .isEqualTo(noteText);
        assertThat(get(patient, "PATIENT", "/api/prescriptions/" + prescriptionId))
                .hasStatusOk()
                .bodyJson()
                .extractingPath("$.medication")
                .isEqualTo(medication);
        assertThat(get(patient, "PATIENT", "/api/prescriptions/" + prescriptionId))
                .bodyJson()
                .extractingPath("$.dose")
                .isEqualTo(dose);
        assertThat(get(patient, "PATIENT", "/api/prescriptions/" + prescriptionId))
                .bodyJson()
                .extractingPath("$.instructions")
                .isEqualTo(instructions);
        assertThat(get(otherPatient, "PATIENT", "/api/notes/" + noteId)).hasStatus(404);
        assertThat(get(otherPatient, "PATIENT", "/api/prescriptions/" + prescriptionId)).hasStatus(404);
        assertThat(get(doctor, "DOCTOR", "/api/notes/" + noteId)).hasStatus(403);
        assertThat(get(doctor, "DOCTOR", "/api/prescriptions/" + prescriptionId)).hasStatus(403);
        assertThat(JSON.readTree(get(otherPatient, "PATIENT", "/api/notes")
                .getResponse().getContentAsString()).isEmpty()).isTrue();
        assertThat(JSON.readTree(get(otherPatient, "PATIENT", "/api/prescriptions")
                .getResponse().getContentAsString()).isEmpty()).isTrue();
    }

    @Test
    void writesRequireAnAcceptedAppointmentMatchingTheDoctorAndPatient() {
        UUID doctor = UUID.randomUUID();
        UUID otherDoctor = UUID.randomUUID();
        UUID patient = UUID.randomUUID();
        UUID otherPatient = UUID.randomUUID();
        UUID requested = appointment(doctor, patient, "REQUESTED");
        UUID accepted = appointment(doctor, patient, "ACCEPTED");
        UUID otherPatientAppointment = appointment(doctor, otherPatient, "ACCEPTED");
        UUID otherDoctorAppointment = appointment(otherDoctor, patient, "ACCEPTED");

        assertThat(post(doctor, "DOCTOR", "/api/notes", noteRequest(patient, requested, "synthetic")))
                .hasStatus(404);
        assertThat(post(doctor, "DOCTOR", "/api/notes",
                noteRequest(patient, UUID.randomUUID(), "synthetic"))).hasStatus(404);
        assertThat(post(doctor, "DOCTOR", "/api/notes",
                noteRequest(otherPatient, accepted, "synthetic"))).hasStatus(404);
        assertThat(post(doctor, "DOCTOR", "/api/notes",
                noteRequest(patient, otherDoctorAppointment, "synthetic"))).hasStatus(404);
        assertThat(post(doctor, "DOCTOR", "/api/prescriptions",
                prescriptionRequest(patient, requested, "m", "d", "i"))).hasStatus(404);
        assertThat(post(doctor, "DOCTOR", "/api/prescriptions",
                prescriptionRequest(patient, otherPatientAppointment, "m", "d", "i"))).hasStatus(404);
        assertThat(sql.sql("select count(*) from notes").query(Long.class).single()).isZero();
        assertThat(sql.sql("select count(*) from prescriptions").query(Long.class).single()).isZero();
    }

    @Test
    void patientsCannotWriteOrMutateRecords() throws Exception {
        UUID doctor = UUID.randomUUID();
        UUID patient = UUID.randomUUID();
        UUID appointment = appointment(doctor, patient, "ACCEPTED");
        MvcTestResult created = post(doctor, "DOCTOR", "/api/notes",
                noteRequest(patient, appointment, "synthetic read-only note"));
        UUID noteId = responseId(created);

        assertThat(post(patient, "PATIENT", "/api/notes",
                noteRequest(patient, appointment, "patient edit"))).hasStatus(403);
        assertThat(mvc.put().uri("/api/notes/" + noteId).header(HttpHeaders.AUTHORIZATION, bearer(patient, "PATIENT"))
                .contentType(MediaType.APPLICATION_JSON).content("{}")).hasStatus(403);
        assertThat(mvc.delete().uri("/api/notes/" + noteId)
                .header(HttpHeaders.AUTHORIZATION, bearer(patient, "PATIENT"))).hasStatus(403);
        assertThat(get(patient, "PATIENT", "/api/notes/" + noteId)).hasStatusOk();
    }

    @Test
    void tamperedRecordContextFailsClosed() throws Exception {
        UUID doctor = UUID.randomUUID();
        UUID patient = UUID.randomUUID();
        UUID appointment = appointment(doctor, patient, "ACCEPTED");
        UUID noteId = responseId(post(doctor, "DOCTOR", "/api/notes",
                noteRequest(patient, appointment, "synthetic-integrity-marker")));

        UUID movedPatient = UUID.randomUUID();
        sql.sql("update notes set patient_id = :other where id = :id")
                .param("other", movedPatient)
                .param("id", noteId)
                .update();
        MvcTestResult denied = get(movedPatient, "PATIENT", "/api/notes/" + noteId);

        assertThat(denied).hasStatus(500).bodyText()
                .contains("Clinical record could not be processed")
                .doesNotContain("synthetic-integrity-marker");
    }

    @Test
    void oldRecordsRemainReadableAfterResumableBatchRotation() throws Exception {
        UUID doctor = UUID.randomUUID();
        UUID patient = UUID.randomUUID();
        UUID appointment = appointment(doctor, patient, "ACCEPTED");
        UUID oldId = UUID.randomUUID();
        var oldCrypto = new ClinicalRecordCrypto(1, TestClinicalCrypto.keyBytes(), new SecureRandom());
        var envelope = oldCrypto.encrypt(oldId, patient, Map.of("content", "synthetic-old-record"));
        notes.save(new Note(oldId, patient, doctor, appointment, Instant.now(), envelope));

        assertThat(get(patient, "PATIENT", "/api/notes/" + oldId))
                .hasStatusOk()
                .bodyJson()
                .extractingPath("$.content")
                .isEqualTo("synthetic-old-record");
        assertThat(mvc.post().uri("/api/admin/clinical-records/rotate")
                .header(HttpHeaders.AUTHORIZATION, bearer(UUID.randomUUID(), "ADMIN")))
                .hasStatusOk()
                .bodyJson()
                .extractingPath("$.rotated")
                .isEqualTo(1);
        assertThat(keyVersion("notes", oldId)).isEqualTo(2);
        assertThat(get(patient, "PATIENT", "/api/notes/" + oldId))
                .hasStatusOk()
                .bodyJson()
                .extractingPath("$.content")
                .isEqualTo("synthetic-old-record");

        UUID newAppointment = appointment(doctor, patient, "ACCEPTED");
        UUID newId = responseId(post(doctor, "DOCTOR", "/api/notes",
                noteRequest(patient, newAppointment, "synthetic-new-record")));
        assertThat(keyVersion("notes", newId)).isEqualTo(2);
    }

    @Test
    void clinicalAndPersonalDataNeverAppearInLogs(CapturedOutput output) throws Exception {
        UUID doctor = UUID.randomUUID();
        UUID patient = UUID.randomUUID();
        UUID appointment = appointment(doctor, patient, "ACCEPTED");
        String marker = "synthetic-private-log-marker";
        UUID noteId = responseId(post(doctor, "DOCTOR", "/api/notes",
                noteRequest(patient, appointment, marker)));

        assertThat(get(patient, "PATIENT", "/api/notes/" + noteId)).hasStatusOk();
        assertThat(get(UUID.randomUUID(), "PATIENT", "/api/notes/" + noteId)).hasStatus(404);
        assertThat(post(doctor, "DOCTOR", "/api/notes", "{\"content\":\"synthetic-malformed-marker\"}"))
                .hasStatus(400)
                .bodyText()
                .doesNotContain("synthetic-malformed-marker");
        UUID movedPatient = UUID.randomUUID();
        sql.sql("update notes set patient_id = :other where id = :id")
                .param("other", movedPatient)
                .param("id", noteId)
                .update();
        assertThat(get(movedPatient, "PATIENT", "/api/notes/" + noteId)).hasStatus(500);
        assertThat(output.getAll())
                .doesNotContain(marker, "synthetic-malformed-marker", patient.toString(), doctor.toString(),
                        appointment.toString(), noteId.toString(), TestClinicalCrypto.encodedVersionOneKey(),
                        TestClinicalCrypto.encodedVersionTwoKey());
    }

    private UUID appointment(UUID doctor, UUID patient, String status) {
        UUID slotId = UUID.randomUUID();
        UUID appointmentId = UUID.randomUUID();
        Instant start = Instant.now().plus(Duration.ofDays(1)).plus(Duration.ofHours(nextSlot++));
        sql.sql("insert into slot (id, doctor_id, starts_at, ends_at, status) "
                        + "values (:id, :doctor, :start, :end, 'OPEN')")
                .param("id", slotId)
                .param("doctor", doctor)
                .param("start", Timestamp.from(start))
                .param("end", Timestamp.from(start.plusSeconds(1800)))
                .update();
        sql.sql("insert into booking (id, slot_id, patient_id, status, version, idempotency_key) "
                        + "values (:id, :slot, :patient, :status, 0, :key)")
                .param("id", appointmentId)
                .param("slot", slotId)
                .param("patient", patient)
                .param("status", status)
                .param("key", UUID.randomUUID())
                .update();
        return appointmentId;
    }

    private MvcTestResult post(UUID subject, String role, String path, String content) {
        return mvc.post().uri(path)
                .header(HttpHeaders.AUTHORIZATION, bearer(subject, role))
                .contentType(MediaType.APPLICATION_JSON)
                .content(content)
                .exchange();
    }

    private MvcTestResult get(UUID subject, String role, String path) {
        return mvc.get().uri(path).header(HttpHeaders.AUTHORIZATION, bearer(subject, role)).exchange();
    }

    private static String bearer(UUID subject, String role) {
        return "Bearer " + TestTokens.sign(TestTokens.claims(subject, role).build());
    }

    private static String noteRequest(UUID patient, UUID appointment, String content) {
        return "{\"patientId\":\"%s\",\"appointmentId\":\"%s\",\"content\":\"%s\"}"
                .formatted(patient, appointment, content);
    }

    private static String prescriptionRequest(UUID patient, UUID appointment, String medication, String dose,
            String instructions) {
        return ("{\"patientId\":\"%s\",\"appointmentId\":\"%s\",\"medication\":\"%s\","
                + "\"dose\":\"%s\",\"instructions\":\"%s\"}")
                        .formatted(patient, appointment, medication, dose, instructions);
    }

    private static UUID responseId(MvcTestResult result) throws Exception {
        return UUID.fromString(JSON.readTree(result.getResponse().getContentAsString()).get("id").asString());
    }

    private int keyVersion(String table, UUID id) {
        return sql.sql("select key_version from " + table + " where id = :id")
                .param("id", id)
                .query(Integer.class)
                .single();
    }

}
