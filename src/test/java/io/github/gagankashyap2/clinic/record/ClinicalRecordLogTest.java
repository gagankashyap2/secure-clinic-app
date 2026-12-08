package io.github.gagankashyap2.clinic.record;

import static io.github.gagankashyap2.clinic.record.ClinicalFixtures.bearer;
import static io.github.gagankashyap2.clinic.record.ClinicalFixtures.noteRequest;
import static io.github.gagankashyap2.clinic.record.ClinicalFixtures.prescriptionRequest;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.gagankashyap2.clinic.TestClinicalCrypto;
import io.github.gagankashyap2.clinic.TestDatabase;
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
    "logging.level.org.apache.coyote=TRACE"
})
@ExtendWith(OutputCaptureExtension.class)
class ClinicalRecordLogTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final HttpClient HTTP = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    @LocalServerPort
    private int port;

    @Autowired
    private JdbcClient sql;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        TestTokens.register(registry);
        TestDatabase.registerNew(registry);
        TestClinicalCrypto.registerVersionTwo(registry);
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

        // Bare words: a JSON parser quotes the token it cannot read.
        for (String path : new String[] {"/api/notes", "/api/prescriptions"}) {
            for (String broken : new String[] {"{\"content\": logBareWordMarker}",
                    "{\"patientId\":\"logUuidMarker\"}", "logDocumentMarker"}) {
                assertStatus(send("POST", path, doctorToken, UUID.randomUUID(), broken), 400);
            }
        }
        sql.sql("update notes set patient_id = :other").param("other", UUID.randomUUID()).update();
        sql.sql("update prescriptions set dose_ciphertext = medication_ciphertext").update();
        assertStatus(send("GET", "/api/prescriptions/" + prescriptionId, patientToken, null, null), 500);

        assertThat(output.getAll())
                // The verbose levels are in effect.
                .contains("ExceptionHandlerExceptionResolver")
                .doesNotContain("log-note-marker", "log-medication-marker", "log-dose-marker",
                        "log-instructions-marker", "log-changed-marker", "logBareWordMarker", "logUuidMarker",
                        "logDocumentMarker")
                .doesNotContain(patient.toString(), doctor.toString(), appointment.toString(), noteId.toString(),
                        prescriptionId.toString())
                .doesNotContain(doctorToken.substring(7), patientToken.substring(7),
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

    private static UUID id(HttpResponse<String> response, int status) {
        assertStatus(response, status);
        return UUID.fromString(JSON.readTree(response.body()).get("id").asString());
    }

    private static void assertStatus(HttpResponse<String> response, int status) {
        assertThat(response.statusCode()).isEqualTo(status);
    }
}
