package io.github.gagankashyap2.clinic.audit;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.gagankashyap2.clinic.TestClinicalCrypto;
import io.github.gagankashyap2.clinic.TestDatabase;
import io.github.gagankashyap2.clinic.TestTokens;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

/** US-10: refused appointment requests and requests without a valid token are recorded too. */
@SpringBootTest(properties = "logging.level.org.springframework.web=INFO")
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class DeniedRequestsTest {

    private record Entry(UUID actor, String role, String action, UUID target, String code, long occurrences) {
    }

    @Autowired
    private MockMvcTester mvc;

    @Autowired
    private DenialRecorder denials;

    @Value("${spring.datasource.url}")
    private String url;

    private final UUID doctor = UUID.randomUUID();
    private final UUID patient = UUID.randomUUID();
    private final UUID admin = UUID.randomUUID();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        TestTokens.register(registry);
        TestDatabase.registerNew(registry);
        TestClinicalCrypto.registerVersionTwo(registry);
    }

    @BeforeEach
    void forgetEarlierDenials() {
        denials.flushAtShutdown();
        owner().sql("truncate audit_log, notes, prescriptions, attachments, booking, slot").update();
        TestDatabase.headFile(url).toFile().delete();
    }

    @AfterEach
    void repair() {
        owner().sql("alter table audit_log drop constraint if exists refuse_all").update();
    }

    @Test
    void anotherUsersBookingOrSlotIsADeniedRequest() {
        UUID slot = slot("OPEN");
        UUID booking = booking(slot);
        UUID stranger = UUID.randomUUID();

        assertThat(send(HttpMethod.GET, "/api/bookings/" + booking, stranger, "PATIENT")).hasStatus(404);
        assertThat(send(HttpMethod.POST, "/api/bookings/" + booking + "/cancel", stranger, "PATIENT")).hasStatus(404);
        assertThat(send(HttpMethod.POST, "/api/bookings/" + booking + "/accept", stranger, "DOCTOR")).hasStatus(404);
        assertThat(send(HttpMethod.POST, "/api/bookings/" + booking + "/refuse", stranger, "DOCTOR")).hasStatus(404);
        assertThat(send(HttpMethod.DELETE, "/api/slots/" + slot, stranger, "DOCTOR")).hasStatus(404);

        assertThat(entries()).containsExactly(
                new Entry(stranger, "PATIENT", "BOOKING_READ", booking, "NO_BOOKING", 1),
                new Entry(stranger, "PATIENT", "BOOKING_CANCEL", booking, "NO_BOOKING", 1),
                new Entry(stranger, "DOCTOR", "BOOKING_ACCEPT", booking, "NO_BOOKING", 1),
                new Entry(stranger, "DOCTOR", "BOOKING_REFUSE", booking, "NO_BOOKING", 1),
                new Entry(stranger, "DOCTOR", "SLOT_REMOVE", slot, "NO_SLOT", 1));
    }

    @Test
    void anOwnRemovedSlotAndAnUnavailableOneAreNotDenials() {
        UUID removed = slot("REMOVED");

        assertThat(send(HttpMethod.DELETE, "/api/slots/" + removed, doctor, "DOCTOR")).hasStatus(404);
        assertThat(mvc.post().uri("/api/bookings")
                .header(HttpHeaders.AUTHORIZATION, bearer(patient, "PATIENT"))
                .header("Idempotency-Key", UUID.randomUUID())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"slotId\":\"" + removed + "\"}")).hasStatus(404);

        assertThat(entries()).isEmpty();
    }

    @Test
    void roleRefusalsNameTheAppointmentActionAndTarget() {
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();

        assertThat(send(HttpMethod.GET, "/api/bookings/" + first, admin, "ADMIN")).hasStatus(403);
        assertThat(send(HttpMethod.GET, "/api/bookings/" + second, admin, "ADMIN")).hasStatus(403);
        assertThat(send(HttpMethod.POST, "/api/bookings/" + first + "/cancel", admin, "ADMIN")).hasStatus(403);
        assertThat(send(HttpMethod.POST, "/api/bookings/" + first + "/accept", admin, "ADMIN")).hasStatus(403);
        assertThat(send(HttpMethod.POST, "/api/bookings/" + first + "/refuse", admin, "ADMIN")).hasStatus(403);
        assertThat(send(HttpMethod.DELETE, "/api/slots/" + first, admin, "ADMIN")).hasStatus(403);
        for (String path : new String[] {"/api/slots", "/api/bookings"}) {
            assertThat(send(HttpMethod.POST, path, admin, "ADMIN")).hasStatus(403);
        }
        // By two users: one user's refusals on the same action are one kind, whichever the route.
        for (String path : new String[] {"/api/slots", "/api/bookings"}) {
            assertThat(send(HttpMethod.GET, path, admin, "ADMIN")).hasStatus(403);
        }
        for (String path : new String[] {"/api/doctor/slots", "/api/doctor/bookings"}) {
            assertThat(send(HttpMethod.GET, path, patient, "PATIENT")).hasStatus(403);
        }
        assertThat(send(HttpMethod.PUT, "/api/admin/users/" + first + "/enabled", patient, "PATIENT")).hasStatus(403);

        assertThat(entries()).extracting(Entry::action, Entry::target, Entry::occurrences)
                .extracting(entry -> entry.toList().toString())
                .containsExactly(
                        row("BOOKING_READ", first), row("BOOKING_READ", second), row("BOOKING_CANCEL", first),
                        row("BOOKING_ACCEPT", first), row("BOOKING_REFUSE", first), row("SLOT_REMOVE", first),
                        row("SLOT_PUBLISH", null), row("BOOKING_CREATE", null), row("SLOT_LIST", null),
                        row("BOOKING_LIST", null), row("SLOT_LIST", null), row("BOOKING_LIST", null),
                        row("USER_SET_ENABLED", first));
    }

    @Test
    void aTokenWithoutAUserIdIsARecordedRefusalOnAppointmentRoutes() {
        String token = "Bearer " + TestTokens.sign(
                TestTokens.claims(patient, "PATIENT").subject("not-a-user-id").build());
        String doctorToken = "Bearer " + TestTokens.sign(
                TestTokens.claims(doctor, "DOCTOR").subject("not-a-user-id").build());

        assertThat(mvc.get().uri("/api/bookings").header(HttpHeaders.AUTHORIZATION, token)).hasStatus(403);
        assertThat(mvc.get().uri("/api/doctor/slots").header(HttpHeaders.AUTHORIZATION, doctorToken)).hasStatus(403);

        assertThat(entries()).extracting(Entry::code).containsExactly("IDENTITY", "IDENTITY");
    }

    @Test
    void requestsWithoutAValidTokenAreOneCountedKind() {
        assertThat(mvc.get().uri("/api/notes/" + UUID.randomUUID())).hasStatus(401);
        assertThat(mvc.post().uri("/api/slots")).hasStatus(401);
        assertThat(mvc.get().uri("/api/me").header(HttpHeaders.AUTHORIZATION, "Bearer secret-token-marker"))
                .hasStatus(401);

        assertThat(entries()).containsExactly(new Entry(null, null, "REQUEST", null, "UNAUTHENTICATED", 1));
        denials.flushAtShutdown();
        assertThat(entries()).extracting(Entry::code, Entry::occurrences)
                .extracting(entry -> entry.toList().toString())
                .containsExactly("[UNAUTHENTICATED, 1]", "[UNAUTHENTICATED, 2]");
    }

    @Test
    void theAnswerStays401WhenItCannotBeRecorded() {
        owner().sql("alter table audit_log add constraint refuse_all check (false) not valid").update();

        assertThat(mvc.get().uri("/api/me")).hasStatus(401).containsHeader(HttpHeaders.WWW_AUTHENTICATE);
        assertThat(mvc.get().uri("/api/me").header(HttpHeaders.AUTHORIZATION, "Bearer not-a-token")).hasStatus(401);
        assertThat(entries()).isEmpty();
    }

    private static String row(String action, UUID target) {
        return "[" + action + ", " + target + ", 1]";
    }

    private static String bearer(UUID subject, String role) {
        return "Bearer " + TestTokens.sign(TestTokens.claims(subject, role).build());
    }

    private MvcTestResult send(HttpMethod method, String path, UUID subject, String role) {
        return mvc.method(method).uri(path).header(HttpHeaders.AUTHORIZATION, bearer(subject, role)).exchange();
    }

    private JdbcClient owner() {
        return TestDatabase.owner(url);
    }

    private java.util.List<Entry> entries() {
        return owner().sql("select * from audit_log order by sequence")
                .query((result, number) -> new Entry(result.getObject("actor_id", UUID.class),
                        result.getString("actor_role"), result.getString("action"),
                        result.getObject("target_id", UUID.class), result.getString("code"),
                        result.getLong("occurrences")))
                .list();
    }

    private UUID slot(String status) {
        UUID id = UUID.randomUUID();
        Instant start = Instant.now().plus(Duration.ofDays(1));
        owner().sql("insert into slot values (:id, :doctor, :start, :end, :status)")
                .param("id", id)
                .param("doctor", doctor)
                .param("start", Timestamp.from(start))
                .param("end", Timestamp.from(start.plusSeconds(1800)))
                .param("status", status)
                .update();
        return id;
    }

    private UUID booking(UUID slot) {
        UUID id = UUID.randomUUID();
        owner().sql("insert into booking values (:id, :slot, :patient, 'REQUESTED', 0, gen_random_uuid())")
                .param("id", id)
                .param("slot", slot)
                .param("patient", patient)
                .update();
        return id;
    }
}
