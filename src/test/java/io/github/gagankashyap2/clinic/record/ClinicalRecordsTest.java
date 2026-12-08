package io.github.gagankashyap2.clinic.record;

import static io.github.gagankashyap2.clinic.record.ClinicalFixtures.bearer;
import static io.github.gagankashyap2.clinic.record.ClinicalFixtures.noteRequest;
import static io.github.gagankashyap2.clinic.record.ClinicalFixtures.prescriptionRequest;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.gagankashyap2.clinic.TestClinicalCrypto;
import io.github.gagankashyap2.clinic.TestDatabase;
import io.github.gagankashyap2.clinic.TestTokens;
import java.io.UnsupportedEncodingException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** Writing and reading clinical records through the API, with key version 2 active. */
// Pinned: log levels set by another test class otherwise carry over within the same JVM.
@SpringBootTest(properties = "logging.level.org.springframework.web=INFO")
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class ClinicalRecordsTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Autowired
    private MockMvcTester mvc;

    @Autowired
    private JdbcClient sql;

    @Autowired
    private DataSource dataSource;

    @Value("${spring.datasource.url}")
    private String url;

    private final UUID doctor = UUID.randomUUID();
    private final UUID patient = UUID.randomUUID();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        TestTokens.register(registry);
        TestDatabase.registerNew(registry);
        TestClinicalCrypto.registerVersionTwo(registry);
    }

    @BeforeEach
    void clearTables() {
        owner().sql("truncate notes, prescriptions, attachments, booking, slot").update();
    }

    // US-06: writing requires an accepted appointment with that patient.

    @ParameterizedTest
    @ValueSource(strings = {"notes", "prescriptions"})
    void writesNeedAMatchingAcceptedAppointment(String type) {
        UUID otherDoctor = UUID.randomUUID();
        UUID otherPatient = UUID.randomUUID();
        UUID accepted = appointment("ACCEPTED");
        List<String> refused = List.of(
                body(type, patient, appointment("REQUESTED"), "synthetic"),
                body(type, patient, appointment("REFUSED"), "synthetic"),
                body(type, patient, appointment("CANCELLED"), "synthetic"),
                body(type, patient, UUID.randomUUID(), "synthetic"),
                body(type, otherPatient, accepted, "synthetic"),
                body(type, patient, ClinicalFixtures.appointment(sql, otherDoctor, patient, "ACCEPTED"), "synthetic"));

        for (String request : refused) {
            assertNoAcceptedAppointment(post(doctor, type, request));
        }
        assertNoAcceptedAppointment(post(otherDoctor, type, body(type, patient, accepted, "synthetic")));
        assertThat(count(type)).isZero();
        assertThat(post(doctor, type, body(type, patient, accepted, "synthetic"))).hasStatus(201);
    }

    @ParameterizedTest
    @ValueSource(strings = {"notes", "prescriptions"})
    void writesAreAllowedFromSlotStartUntilADayAfterItsEnd(String type) {
        Instant now = Instant.now();
        UUID notStarted = appointment(now.plus(Duration.ofMinutes(5)), now.plus(Duration.ofMinutes(35)));
        UUID tooLate = appointment(now.minus(Duration.ofHours(26)),
                now.minus(Duration.ofHours(24).plusMinutes(5)));
        UUID running = appointment(now.minus(Duration.ofMinutes(5)), now.plus(Duration.ofMinutes(5)));
        UUID justInTime = appointment(now.minus(Duration.ofHours(24)),
                now.minus(Duration.ofHours(24).minusMinutes(5)));

        assertNoAcceptedAppointment(post(doctor, type, body(type, patient, notStarted, "synthetic")));
        assertNoAcceptedAppointment(post(doctor, type, body(type, patient, tooLate, "synthetic")));
        assertThat(count(type)).isZero();
        assertThat(post(doctor, type, body(type, patient, running, "synthetic"))).hasStatus(201);
        assertThat(post(doctor, type, body(type, patient, justInTime, "synthetic"))).hasStatus(201);
    }

    @ParameterizedTest
    @ValueSource(strings = {"notes", "prescriptions"})
    void aCancellationUnderWayWins(String type) throws Exception {
        UUID appointment = appointment("ACCEPTED");
        try (ExecutorService executor = Executors.newSingleThreadExecutor();
                Connection cancellation = dataSource.getConnection();
                Statement statement = cancellation.createStatement()) {
            cancellation.setAutoCommit(false);
            statement.executeUpdate("update booking set status = 'CANCELLED', version = version + 1 where id = '"
                    + appointment + "'");
            Future<MvcTestResult> write =
                    executor.submit(() -> post(doctor, type, body(type, patient, appointment, "synthetic")));
            awaitBlocked(List.of(write));
            cancellation.commit();

            assertNoAcceptedAppointment(write.get());
        }
        assertThat(count(type)).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"notes", "prescriptions"})
    void aCancellationWaitsForAWriteUnderWay(String type) throws Exception {
        UUID appointment = appointment("ACCEPTED");
        try (ExecutorService executor = Executors.newSingleThreadExecutor();
                Connection blocker = TestDatabase.ownerDataSource(url).getConnection();
                Statement statement = blocker.createStatement()) {
            // Holds the write between its appointment check and its commit.
            blocker.setAutoCommit(false);
            statement.execute("lock table " + type + " in exclusive mode");
            Future<MvcTestResult> write =
                    executor.submit(() -> post(doctor, type, body(type, patient, appointment, "synthetic")));
            awaitBlocked(List.of(write));
            try (Connection cancellation = dataSource.getConnection();
                    Statement update = cancellation.createStatement()) {
                cancellation.setAutoCommit(false);
                update.execute("set local lock_timeout = '200ms'");
                assertThatThrownBy(() -> update.executeUpdate(
                                "update booking set status = 'CANCELLED' where id = '" + appointment + "'"))
                        .isInstanceOf(SQLException.class)
                        .hasMessageContaining("lock timeout");
                cancellation.rollback();
            } finally {
                blocker.rollback();
            }

            assertThat(write.get()).hasStatus(201);
        }
    }

    // US-06: clinical fields are encrypted in the database.

    @Test
    void noStoredColumnHoldsPlaintext() throws Exception {
        UUID appointment = appointment("ACCEPTED");
        UUID noteId = created(post(doctor, "notes", noteRequest(patient, appointment, "plain-note-marker")));
        UUID prescriptionId = created(post(doctor, "prescriptions", prescriptionRequest(patient, appointment,
                "plain-medication-marker", "plain-dose-marker", "plain-instructions-marker")));

        for (String type : List.of("notes", "prescriptions")) {
            Map<String, Object> row = sql.sql("select * from " + type).query().singleRow();
            for (Object value : row.values()) {
                String stored = value instanceof byte[] bytes
                        ? new String(bytes, StandardCharsets.ISO_8859_1)
                        : String.valueOf(value);
                assertThat(stored).doesNotContain("plain-note-marker", "plain-medication-marker",
                        "plain-dose-marker", "plain-instructions-marker");
            }
        }
        assertThat(get(patient, "PATIENT", "/api/notes/" + noteId))
                .hasStatusOk()
                .bodyJson()
                .extractingPath("$.content").isEqualTo("plain-note-marker");
        assertThat(get(patient, "PATIENT", "/api/prescriptions/" + prescriptionId))
                .hasStatusOk()
                .bodyJson()
                .isLenientlyEqualTo("{\"medication\":\"plain-medication-marker\",\"dose\":\"plain-dose-marker\","
                        + "\"instructions\":\"plain-instructions-marker\"}");
    }

    // US-06: ciphertext moved to another patient or record fails to decrypt.

    @Test
    void movedOrSwappedCiphertextCannotBeRead() throws Exception {
        UUID appointment = appointment("ACCEPTED");
        UUID first = created(post(doctor, "notes", noteRequest(patient, appointment, "first-marker")));
        UUID second = created(post(doctor, "notes", noteRequest(patient, appointment, "second-marker")));
        UUID prescription = created(post(doctor, "prescriptions",
                prescriptionRequest(patient, appointment, "medication-marker", "dose-marker", "text-marker")));

        owner().sql("update notes n set wrapped_dek_nonce = o.wrapped_dek_nonce, "
                        + "wrapped_dek_ciphertext = o.wrapped_dek_ciphertext, content_nonce = o.content_nonce, "
                        + "content_ciphertext = o.content_ciphertext from notes o where n.id = :to and o.id = :from")
                .param("to", second)
                .param("from", first)
                .update();
        assertUnreadable(get(patient, "PATIENT", "/api/notes/" + second));

        owner().sql("update prescriptions set medication_nonce = dose_nonce, medication_ciphertext = dose_ciphertext, "
                        + "dose_nonce = medication_nonce, dose_ciphertext = medication_ciphertext")
                .update();
        assertUnreadable(get(patient, "PATIENT", "/api/prescriptions/" + prescription));

        UUID otherPatient = UUID.randomUUID();
        owner().sql("update notes set patient_id = :other where id = :id")
                .param("other", otherPatient)
                .param("id", first)
                .update();
        assertUnreadable(get(otherPatient, "PATIENT", "/api/notes/" + first));
        assertUnreadable(get(otherPatient, "PATIENT", "/api/notes"));
    }

    // US-07: new records use the new key version.

    @Test
    void newRecordsOfBothTypesUseTheActiveKeyVersion() {
        UUID appointment = appointment("ACCEPTED");
        assertThat(post(doctor, "notes", noteRequest(patient, appointment, "synthetic"))).hasStatus(201);
        assertThat(post(doctor, "prescriptions", prescriptionRequest(patient, appointment, "m", "d", "i")))
                .hasStatus(201);

        for (String type : List.of("notes", "prescriptions")) {
            assertThat(sql.sql("select key_version from " + type).query(Integer.class).list()).containsExactly(2);
        }
    }

    // US-08: a patient gets only their own records.

    @ParameterizedTest
    @ValueSource(strings = {"notes", "prescriptions"})
    void patientsGetOnlyTheirOwnRecords(String type) throws Exception {
        UUID otherPatient = UUID.randomUUID();
        UUID own = created(post(doctor, type, body(type, patient, appointment("ACCEPTED"), "own-marker")));
        UUID others = created(post(doctor, type, body(type, otherPatient,
                ClinicalFixtures.appointment(sql, doctor, otherPatient, "ACCEPTED"), "other-marker")));
        String path = "/api/" + type + "/";

        MvcTestResult foreign = get(patient, "PATIENT", path + others);
        MvcTestResult missing = get(patient, "PATIENT", path + UUID.randomUUID());
        assertThat(foreign).hasStatus(404);
        assertThat(missing).hasStatus(404);
        assertThat(withoutInstance(foreign)).isEqualTo(withoutInstance(missing));

        assertThat(listedIds(patient, type)).containsExactly(own);
        assertThat(listedIds(otherPatient, type)).containsExactly(others);
        assertThat(listedIds(UUID.randomUUID(), type)).isEmpty();
        assertThat(get(patient, "PATIENT", path + own)).hasStatusOk();
    }

    @ParameterizedTest
    @ValueSource(strings = {"notes", "prescriptions"})
    void adminsAndDoctorsCannotReadAndNobodyCanChangeARecord(String type) throws Exception {
        UUID appointment = appointment("ACCEPTED");
        UUID id = created(post(doctor, type, body(type, patient, appointment, "synthetic")));
        String path = "/api/" + type;

        for (String role : List.of("ADMIN", "DOCTOR")) {
            // Even with the patient's own id as subject.
            assertThat(get(patient, role, path)).hasStatus(403);
            assertThat(get(patient, role, path + "/" + id)).hasStatus(403);
        }
        for (String role : List.of("ADMIN", "PATIENT")) {
            assertThat(post(doctor, role, type, UUID.randomUUID(), body(type, patient, appointment, "x")))
                    .hasStatus(403);
        }
        for (String role : List.of("ADMIN", "PATIENT", "DOCTOR")) {
            assertThat(mvc.put().uri(path + "/" + id).header(HttpHeaders.AUTHORIZATION, bearer(patient, role))
                    .contentType(MediaType.APPLICATION_JSON).content("{}")).hasStatus(403);
            assertThat(mvc.delete().uri(path + "/" + id)
                    .header(HttpHeaders.AUTHORIZATION, bearer(patient, role))).hasStatus(403);
        }
        assertThat(count(type)).isEqualTo(1);
    }

    // Idempotency.

    @ParameterizedTest
    @ValueSource(strings = {"notes", "prescriptions"})
    void repeatingARequestReturnsItsRecordAndChangingItIsRefused(String type) throws Exception {
        UUID appointment = appointment("ACCEPTED");
        UUID key = UUID.randomUUID();
        String request = body(type, patient, appointment, "synthetic");
        MvcTestResult first = post(doctor, "DOCTOR", type, key, request);
        assertThat(first).hasStatus(201);

        // A retry still answers after the write window has closed and the booking has changed.
        sql.sql("update booking set status = 'CANCELLED'").update();
        MvcTestResult again = post(doctor, "DOCTOR", type, key, request);
        assertThat(again).hasStatus(201);
        assertThat(text(again)).isEqualTo(text(first));
        sql.sql("update booking set status = 'ACCEPTED'").update();

        UUID otherPatient = UUID.randomUUID();
        List<String> changed = new ArrayList<>(List.of(
                body(type, patient, appointment, "synthetic-changed"),
                body(type, otherPatient, appointment, "synthetic"),
                body(type, patient, appointment("ACCEPTED"), "synthetic")));
        if (type.equals("prescriptions")) {
            changed.add(prescriptionRequest(patient, appointment, "synthetic", "changed", "synthetic"));
            changed.add(prescriptionRequest(patient, appointment, "synthetic", "synthetic", "changed"));
        }
        for (String other : changed) {
            assertKeyReused(post(doctor, "DOCTOR", type, key, other));
        }
        String otherType = type.equals("notes") ? "prescriptions" : "notes";
        assertKeyReused(post(doctor, "DOCTOR", otherType, key, body(otherType, patient, appointment, "synthetic")));
        assertThat(count(type)).isEqualTo(1);
        assertThat(count(otherType)).isZero();

        // Keys belong to one doctor.
        UUID otherDoctor = UUID.randomUUID();
        UUID theirs = ClinicalFixtures.appointment(sql, otherDoctor, patient, "ACCEPTED");
        MvcTestResult other = post(otherDoctor, "DOCTOR", type, key, body(type, patient, theirs, "synthetic"));
        assertThat(other).hasStatus(201);
        assertThat(created(other)).isNotEqualTo(created(first));
    }

    @ParameterizedTest
    @ValueSource(strings = {"notes", "prescriptions"})
    void parallelRepeatsStoreOneRecord(String type) throws Exception {
        UUID appointment = appointment("ACCEPTED");
        UUID key = UUID.randomUUID();
        String request = body(type, patient, appointment, "synthetic");
        List<Future<MvcTestResult>> writes = new ArrayList<>();
        try (ExecutorService executor = Executors.newFixedThreadPool(5);
                Connection blocker = TestDatabase.ownerDataSource(url).getConnection();
                Statement statement = blocker.createStatement()) {
            // Holds the inserts back until every request is under way.
            blocker.setAutoCommit(false);
            statement.execute("lock table " + type + " in exclusive mode");
            for (int i = 0; i < 5; i++) {
                writes.add(executor.submit(() -> post(doctor, "DOCTOR", type, key, request)));
            }
            awaitBlocked(writes);
            blocker.rollback();
        }

        List<UUID> ids = new ArrayList<>();
        for (Future<MvcTestResult> write : writes) {
            assertThat(write.get()).hasStatus(201);
            ids.add(created(write.get()));
        }
        assertThat(ids).containsOnly(ids.getFirst());
        assertThat(count(type)).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"notes", "prescriptions"})
    void badRequestsGetConstantText(String type) {
        UUID appointment = appointment("ACCEPTED");
        String valid = body(type, patient, appointment, "synthetic");

        for (String request : List.of("", "null", "[]", "{}", "{\"patientId\": broken-marker",
                valid.replace(patient.toString(), "not-a-uuid-marker"),
                body(type, patient, appointment, " "),
                body(type, patient, appointment, "x".repeat(4001)),
                body(type, patient, appointment, "\\ud800"))) {
            assertInvalid(post(doctor, type, request), "marker");
        }
        assertInvalid(mvc.post().uri("/api/" + type).header(HttpHeaders.AUTHORIZATION, bearer(doctor, "DOCTOR"))
                .contentType(MediaType.APPLICATION_JSON).content(valid).exchange(), "synthetic");
        assertInvalid(mvc.post().uri("/api/" + type).header(HttpHeaders.AUTHORIZATION, bearer(doctor, "DOCTOR"))
                .header("Idempotency-Key", "not-a-uuid-marker")
                .contentType(MediaType.APPLICATION_JSON).content(valid).exchange(), "synthetic");
        assertThat(count(type)).isZero();
    }

    private JdbcClient owner() {
        return TestDatabase.owner(url);
    }

    private UUID appointment(String status) {
        return ClinicalFixtures.appointment(sql, doctor, patient, status);
    }

    private UUID appointment(Instant start, Instant end) {
        return ClinicalFixtures.appointment(sql, doctor, patient, "ACCEPTED", start, end);
    }

    /** A request for either type; the text fills the note or the medication, dose and instructions. */
    private static String body(String type, UUID patient, UUID appointment, String text) {
        return type.equals("notes")
                ? noteRequest(patient, appointment, text)
                : prescriptionRequest(patient, appointment, text, "synthetic", "synthetic");
    }

    private MvcTestResult post(UUID subject, String type, String content) {
        return post(subject, "DOCTOR", type, UUID.randomUUID(), content);
    }

    private MvcTestResult post(UUID subject, String role, String type, UUID idempotencyKey, String content) {
        return mvc.post().uri("/api/" + type)
                .header(HttpHeaders.AUTHORIZATION, bearer(subject, role))
                .header("Idempotency-Key", idempotencyKey)
                .contentType(MediaType.APPLICATION_JSON)
                .content(content)
                .exchange();
    }

    private MvcTestResult get(UUID subject, String role, String path) {
        return mvc.get().uri(path).header(HttpHeaders.AUTHORIZATION, bearer(subject, role)).exchange();
    }

    private long count(String type) {
        return sql.sql("select count(*) from " + type).query(Long.class).single();
    }

    /** Waits until each request is either held by a database lock or finished. */
    private void awaitBlocked(List<Future<MvcTestResult>> requests) throws InterruptedException {
        Instant deadline = Instant.now().plusSeconds(2);
        while (Instant.now().isBefore(deadline)) {
            long blocked = owner().sql("select count(*) from pg_stat_activity "
                            + "where datname = current_database() and wait_event_type = 'Lock'")
                    .query(Long.class)
                    .single();
            if (blocked + requests.stream().filter(Future::isDone).count() >= requests.size()) {
                return;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("Requests neither blocked nor finished");
    }

    private static void assertNoAcceptedAppointment(MvcTestResult result) {
        assertThat(result).hasStatus(404).bodyJson().extractingPath("$.detail").isEqualTo("No accepted appointment");
    }

    private static void assertKeyReused(MvcTestResult result) {
        assertThat(result).hasStatus(422).bodyJson().extractingPath("$.detail")
                .isEqualTo("Idempotency key was used for another request");
    }

    private static void assertInvalid(MvcTestResult result, String absent) {
        assertThat(result).hasStatus(400).bodyText().contains("\"Invalid request\"").doesNotContain(absent);
    }

    private static void assertUnreadable(MvcTestResult result) {
        assertThat(result).hasStatus(500).bodyText()
                .contains("Clinical record could not be processed")
                .doesNotContain("-marker");
    }

    private static String text(MvcTestResult result) throws UnsupportedEncodingException {
        return result.getResponse().getContentAsString();
    }

    private static UUID created(MvcTestResult result)
            throws UnsupportedEncodingException, ExecutionException, InterruptedException {
        assertThat(result).hasStatus(201);
        return UUID.fromString(JSON.readTree(text(result)).get("id").asString());
    }

    private List<UUID> listedIds(UUID reader, String type) throws UnsupportedEncodingException {
        MvcTestResult list = get(reader, "PATIENT", "/api/" + type);
        assertThat(list).hasStatusOk();
        List<UUID> ids = new ArrayList<>();
        for (JsonNode record : JSON.readTree(text(list))) {
            ids.add(UUID.fromString(record.get("id").asString()));
        }
        return ids;
    }

    /** The problem detail without the request path, which differs between two ids. */
    private static JsonNode withoutInstance(MvcTestResult result) throws UnsupportedEncodingException {
        ObjectNode problem = (ObjectNode) JSON.readTree(text(result));
        problem.remove("instance");
        return problem;
    }
}
