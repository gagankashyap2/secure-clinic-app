package io.github.gagankashyap2.clinic.appointment;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.gagankashyap2.clinic.TestClinicalCrypto;
import io.github.gagankashyap2.clinic.TestDatabase;
import io.github.gagankashyap2.clinic.TestTokens;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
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
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** US-16: reminders are the caller's own accepted appointments that start soon, and nothing more. */
@SpringBootTest(properties = "logging.level.org.springframework.web=INFO")
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class ReminderTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Autowired
    private MockMvcTester mvc;


    @Value("${spring.datasource.url}")
    private String url;

    private final UUID patientOne = UUID.randomUUID();
    private final UUID patientTwo = UUID.randomUUID();
    private final UUID doctorOne = UUID.randomUUID();
    private final UUID doctorTwo = UUID.randomUUID();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        TestTokens.register(registry);
        TestDatabase.registerNew(registry);
        TestClinicalCrypto.register(registry);
    }

    @BeforeEach
    void emptyTheTables() {
        owner().sql("truncate audit_log, notes, prescriptions, attachments, booking, slot").update();
        TestDatabase.headFile(url).toFile().delete();
    }

    @Test
    void everyoneSeesOnlyTheirOwnAppointments() {
        UUID first = booking(doctorOne, patientOne, hours(2), "ACCEPTED");
        UUID second = booking(doctorTwo, patientTwo, hours(3), "ACCEPTED");

        assertThat(ids(get("/api/reminders", patientOne, "PATIENT"))).containsExactly(first);
        assertThat(ids(get("/api/reminders", doctorOne, "DOCTOR"))).containsExactly(first);
        assertThat(ids(get("/api/reminders", patientTwo, "PATIENT"))).containsExactly(second);
        assertThat(ids(get("/api/reminders", doctorTwo, "DOCTOR"))).containsExactly(second);
        assertThat(ids(get("/api/reminders", UUID.randomUUID(), "PATIENT"))).isEmpty();
        assertThat(ids(get("/api/reminders", UUID.randomUUID(), "DOCTOR"))).isEmpty();
        // An id in the query is never read: the caller is the token's subject.
        assertThat(ids(get("/api/reminders?patientId=" + patientTwo, patientOne, "PATIENT")))
                .containsExactly(first);
    }

    @Test
    void aReminderHoldsTheIdAndTheTimesOnly() {
        UUID booking = booking(doctorOne, patientOne, hours(2), "ACCEPTED");

        for (var caller : List.of(patientOne, doctorOne)) {
            String body = body(get("/api/reminders", caller, caller == patientOne ? "PATIENT" : "DOCTOR"));
            JsonNode reminder = JSON.readTree(body).get(0);

            assertThat(reminder.propertyNames()).containsExactlyInAnyOrder("id", "start", "end");
            assertThat(reminder.get("id").asString()).isEqualTo(booking.toString());
            assertThat(body).doesNotContain(patientOne.toString(), doctorOne.toString(), "ACCEPTED", "status");
        }
    }

    @Test
    void onlyAcceptedAppointmentsInTheWindowAreListed() {
        UUID accepted = booking(doctorOne, patientOne, hours(5), "ACCEPTED");
        booking(doctorTwo, patientOne, hours(6), "REQUESTED");
        booking(doctorOne, patientTwo, hours(7), "REFUSED");
        booking(doctorTwo, patientTwo, hours(8), "CANCELLED");
        booking(doctorOne, patientOne, hours(-2), "ACCEPTED");
        UUID tomorrow = booking(doctorOne, patientOne, hours(30), "ACCEPTED");
        UUID later = booking(doctorOne, patientOne, hours(60), "ACCEPTED");
        booking(doctorOne, patientOne, hours(80), "ACCEPTED");

        assertThat(ids(get("/api/reminders", patientOne, "PATIENT"))).containsExactly(accepted);
        assertThat(ids(get("/api/reminders?hours=24", doctorOne, "DOCTOR"))).containsExactly(accepted);
        assertThat(ids(get("/api/reminders?hours=48", patientOne, "PATIENT"))).containsExactly(accepted, tomorrow);
        assertThat(ids(get("/api/reminders?hours=72", patientOne, "PATIENT")))
                .containsExactly(accepted, tomorrow, later);
        assertThat(ids(get("/api/reminders?hours=1", patientOne, "PATIENT"))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "73", "1000", "abc", "2.5", "99999999999"})
    void anInvalidWindowIsRejected(String hours) {
        assertThat(mvc.get().uri("/api/reminders?hours=" + hours)
                .header(HttpHeaders.AUTHORIZATION, bearer(patientOne, "PATIENT"))).hasStatus(400);
    }

    @Test
    void anAdministratorIsRefusedAndTheRefusalIsRecorded() {
        UUID admin = UUID.randomUUID();
        booking(doctorOne, patientOne, hours(2), "ACCEPTED");

        MvcTestResult refused = mvc.get().uri("/api/reminders")
                .header(HttpHeaders.AUTHORIZATION, bearer(admin, "ADMIN")).exchange();

        assertThat(refused).hasStatus(403);
        assertThat(body(refused)).doesNotContain(patientOne.toString());
        assertThat(owner().sql("select actor_id::text || ' ' || actor_role || ' ' || action || ' ' || outcome "
                        + "|| ' ' || code from audit_log").query(String.class).list())
                .containsExactly(admin + " ADMIN REMINDER_LIST DENIED ROLE");
        assertThat(mvc.get().uri("/api/reminders")).hasStatus(401);
    }

    private Instant hours(int offset) {
        return Instant.now().plus(Duration.ofHours(offset));
    }

    private UUID booking(UUID doctor, UUID patient, Instant start, String status) {
        UUID slot = UUID.randomUUID();
        UUID booking = UUID.randomUUID();
        owner().sql("insert into slot values (:id, :doctor, :start, :end, 'OPEN')")
                .param("id", slot)
                .param("doctor", doctor)
                .param("start", Timestamp.from(start))
                .param("end", Timestamp.from(start.plusSeconds(1800)))
                .update();
        owner().sql("insert into booking values (:id, :slot, :patient, :status, 0, gen_random_uuid())")
                .param("id", booking)
                .param("slot", slot)
                .param("patient", patient)
                .param("status", status)
                .update();
        return booking;
    }

    private MvcTestResult get(String path, UUID subject, String role) {
        MvcTestResult result = mvc.get().uri(path).header(HttpHeaders.AUTHORIZATION, bearer(subject, role)).exchange();
        assertThat(result).hasStatusOk();
        return result;
    }

    private static String body(MvcTestResult result) {
        return new String(result.getResponse().getContentAsByteArray(), java.nio.charset.StandardCharsets.UTF_8);
    }

    private static List<UUID> ids(MvcTestResult result) {
        List<UUID> ids = new ArrayList<>();
        JSON.readTree(body(result))
                .forEach(reminder -> ids.add(UUID.fromString(reminder.get("id").asString())));
        return ids;
    }

    private static String bearer(UUID subject, String role) {
        return "Bearer " + TestTokens.sign(TestTokens.claims(subject, role).build());
    }

    private JdbcClient owner() {
        return TestDatabase.owner(url);
    }
}
