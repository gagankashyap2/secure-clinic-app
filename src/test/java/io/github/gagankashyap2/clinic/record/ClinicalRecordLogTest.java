package io.github.gagankashyap2.clinic.record;

import static io.github.gagankashyap2.clinic.record.ClinicalFixtures.bearer;
import static io.github.gagankashyap2.clinic.record.ClinicalFixtures.noteRequest;
import static io.github.gagankashyap2.clinic.record.ClinicalFixtures.prescriptionRequest;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.gagankashyap2.clinic.TestClinicalCrypto;
import io.github.gagankashyap2.clinic.TestDatabase;
import io.github.gagankashyap2.clinic.TestObjectStore;
import io.github.gagankashyap2.clinic.TestTokens;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.json.JsonMapper;

/**
 * Real HTTP through Tomcat with verbose logging. Coyote is set to TRACE, where Tomcat logs raw requests,
 * above its http11 package, so only the application's own setting keeps them out of the log.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "logging.level.web=TRACE",
    "logging.level.org.springframework.web=TRACE",
    "logging.level.org.springframework.security=DEBUG",
    "logging.level.org.apache.coyote=TRACE",
    // Above Tomcat's parameter parser, which logs query values.
    "logging.level.org.apache.tomcat=TRACE",
    // Above the S3 SDK's and the JDK HTTP client's packages, which log requests with signatures and ids.
    "logging.level.software=TRACE",
    "logging.level.software.amazon=TRACE",
    "logging.level.sun=TRACE",
    "logging.level.sun.net=TRACE"
})
@ExtendWith(OutputCaptureExtension.class)
class ClinicalRecordLogTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final HttpClient HTTP = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    @LocalServerPort
    private int port;

    @Autowired
    private JdbcClient sql;

    @Value("${spring.datasource.url}")
    private String url;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        TestTokens.register(registry);
        TestDatabase.registerNew(registry);
        TestClinicalCrypto.registerVersionTwo(registry);
        TestObjectStore.register(registry);
    }

    // US-06: no clinical data or personal data appears in logs.

    @Test
    void clinicalAndPersonalDataNeverAppearInLogs(CapturedOutput output) throws Exception {
        UUID doctor = UUID.randomUUID();
        UUID patient = UUID.randomUUID();
        UUID appointment = ClinicalFixtures.appointment(sql, doctor, patient, "ACCEPTED");
        String doctorToken = bearer(doctor, "DOCTOR");
        String patientToken = bearer(patient, "PATIENT");
        UUID key = UUID.randomUUID();

        String note = noteRequest(patient, appointment, "log-note-marker");
        String prescription = prescriptionRequest(patient, appointment, "log-medication-marker",
                "log-dose-marker", "log-instructions-marker");
        UUID noteId = id(send("POST", "/api/notes", doctorToken, key, note), 201);
        UUID prescriptionId = id(send("POST", "/api/prescriptions", doctorToken, UUID.randomUUID(), prescription), 201);
        assertStatus(send("POST", "/api/notes", doctorToken, key, note), 201);
        assertStatus(send("POST", "/api/notes", doctorToken, key,
                noteRequest(patient, appointment, "log-changed-marker")), 422);
        for (String path : new String[] {"/api/notes", "/api/notes/" + noteId, "/api/prescriptions",
                "/api/prescriptions/" + prescriptionId}) {
            assertStatus(send("GET", path, patientToken, null, null), 200);
        }
        assertStatus(send("GET", "/api/notes/" + noteId, bearer(UUID.randomUUID(), "PATIENT"), null, null), 404);

        // Consent, a doctor's reads, role denials, emergency reads and the log check.
        UUID otherDoctor = UUID.randomUUID();
        UUID admin = UUID.randomUUID();
        String otherDoctorToken = bearer(otherDoctor, "DOCTOR");
        String adminToken = bearer(admin, "ADMIN");
        String ofPatient = "/api/doctor/patients/" + patient;
        assertStatus(send("GET", ofPatient + "/notes", doctorToken, null, null), 403);
        assertStatus(send("GET", ofPatient + "/prescriptions/" + prescriptionId, otherDoctorToken, null, null), 403);
        assertStatus(send("PUT", "/api/consents/" + doctor, patientToken, null, null), 204);
        assertStatus(send("GET", "/api/consents", patientToken, null, null), 200);
        for (String path : new String[] {"/notes", "/notes/" + noteId, "/prescriptions",
                "/prescriptions/" + prescriptionId}) {
            assertStatus(send("GET", ofPatient + path, doctorToken, null, null), 200);
        }
        assertStatus(send("GET", "/api/notes/" + noteId, adminToken, null, null), 403);
        assertStatus(send("DELETE", "/api/consents/" + doctor, patientToken, null, null), 204);
        String breakGlass = "/api/admin/patients/" + patient + "/break-glass";
        assertStatus(send("POST", breakGlass, adminToken, null, "{\"reason\":\"log-reason-marker text\"}"), 200);
        assertStatus(send("POST", breakGlass, adminToken, null, "{\"reason\":\"logShort\"}"), 400);
        assertStatus(send("POST", breakGlass, adminToken, null, "{\"reason\": logReasonWordMarker}"), 400);
        assertStatus(send("POST", breakGlass, doctorToken, null, "{\"reason\":\"log-refused-marker text\"}"), 403);
        assertStatus(send("GET", "/api/break-glass", patientToken, null, null), 200);
        assertStatus(send("GET", "/api/admin/audit/verify", adminToken, null, null), 200);

        // Attachments: written, replayed, read every way, refused and damaged.
        String upload = "/api/attachments?patientId=" + patient + "&appointmentId=" + appointment;
        UUID fileKey = UUID.randomUUID();
        UUID fileId = id(sendFile(upload, doctorToken, fileKey, "%PDF-log-file-marker"), 201);
        assertStatus(sendFile(upload, doctorToken, fileKey, "%PDF-log-file-marker"), 201);
        assertStatus(sendFile(upload, doctorToken, fileKey, "%PDF-log-other-file-marker"), 422);
        assertStatus(sendFile(upload, doctorToken, UUID.randomUUID(), "log-not-a-pdf-marker"), 415);
        assertStatus(sendFile(upload, patientToken, UUID.randomUUID(), "%PDF-log-refused-file-marker"), 403);
        assertStatus(sendFile("/api/attachments?patientId=logQueryMarker&appointmentId=" + appointment, doctorToken,
                UUID.randomUUID(), "%PDF-log-file-marker"), 400);
        assertStatus(send("GET", "/api/attachments", patientToken, null, null), 200);
        assertStatus(send("GET", "/api/attachments/" + fileId, patientToken, null, null), 200);
        assertStatus(send("GET", "/api/attachments/" + fileId, bearer(UUID.randomUUID(), "PATIENT"), null, null), 404);
        assertStatus(send("GET", ofPatient + "/attachments/" + fileId, doctorToken, null, null), 403);
        assertStatus(send("PUT", "/api/consents/" + doctor, patientToken, null, null), 204);
        assertStatus(send("GET", ofPatient + "/attachments", doctorToken, null, null), 200);
        assertStatus(send("GET", ofPatient + "/attachments/" + fileId, doctorToken, null, null), 200);
        assertStatus(send("DELETE", "/api/consents/" + doctor, patientToken, null, null), 204);
        assertStatus(send("POST", breakGlass + "/attachments/" + fileId, adminToken, null,
                "{\"reason\":\"log-file-reason-marker text\"}"), 200);
        // A row whose object does not exist: the store's error names the object.
        UUID gone = UUID.randomUUID();
        TestDatabase.owner(url).sql("update attachments set id = :gone").param("gone", gone).update();
        assertStatus(send("GET", "/api/attachments/" + gone, patientToken, null, null), 500);

        // Bare words: a JSON parser quotes the token it cannot read.
        for (String path : new String[] {"/api/notes", "/api/prescriptions"}) {
            for (String broken : new String[] {"{\"content\": logBareWordMarker}",
                    "{\"patientId\":\"logUuidMarker\"}", "logDocumentMarker"}) {
                assertStatus(send("POST", path, doctorToken, UUID.randomUUID(), broken), 400);
            }
        }
        JdbcClient owner = TestDatabase.owner(url);
        owner.sql("update notes set patient_id = :other").param("other", UUID.randomUUID()).update();
        owner.sql("update prescriptions set dose_ciphertext = medication_ciphertext").update();
        assertStatus(send("GET", "/api/prescriptions/" + prescriptionId, patientToken, null, null), 500);
        // The log cannot be written: the refusal and the failure are logged without any data.
        owner.sql("alter table audit_log add constraint refuse_all check (false) not valid").update();
        assertStatus(send("GET", "/api/notes", patientToken, null, null), 503);
        assertStatus(send("GET", ofPatient + "/prescriptions", doctorToken, null, null), 403);

        assertThat(output.getAll())
                // The verbose levels are in effect.
                .contains("ExceptionHandlerExceptionResolver")
                .doesNotContain("log-note-marker", "log-medication-marker", "log-dose-marker",
                        "log-instructions-marker", "log-changed-marker", "logBareWordMarker", "logUuidMarker",
                        "logDocumentMarker", "log-reason-marker", "logShort", "logReasonWordMarker",
                        "log-refused-marker")
                .doesNotContain("log-file-marker", "log-other-file-marker", "log-not-a-pdf-marker",
                        "log-refused-file-marker", "log-file-reason-marker", "logQueryMarker")
                .doesNotContain(fileId.toString(), gone.toString(), TestObjectStore.appSecret(),
                        TestObjectStore.setupSecret())
                .doesNotContain(patient.toString(), doctor.toString(), appointment.toString(), noteId.toString(),
                        prescriptionId.toString(), otherDoctor.toString(), admin.toString())
                .doesNotContain(doctorToken.substring(7), patientToken.substring(7), adminToken.substring(7),
                        TestClinicalCrypto.encodedVersionOneKey(), TestClinicalCrypto.encodedVersionTwoKey());
    }

    private HttpResponse<String> send(String method, String path, String token, UUID idempotencyKey, String body)
            throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Authorization", token)
                .method(method, body == null
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body));
        if (body != null) {
            request.header("Content-Type", "application/json");
        }
        if (idempotencyKey != null) {
            request.header("Idempotency-Key", idempotencyKey.toString());
        }
        return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> sendFile(String path, String token, UUID idempotencyKey, String file)
            throws IOException, InterruptedException {
        return HTTP.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Authorization", token)
                .header("Content-Type", "application/octet-stream")
                .header("Idempotency-Key", idempotencyKey.toString())
                .POST(HttpRequest.BodyPublishers.ofString(file))
                .build(), HttpResponse.BodyHandlers.ofString());
    }

    private static UUID id(HttpResponse<String> response, int status) {
        assertStatus(response, status);
        return UUID.fromString(JSON.readTree(response.body()).get("id").asString());
    }

    private static void assertStatus(HttpResponse<String> response, int status) {
        assertThat(response.statusCode()).isEqualTo(status);
    }
}
