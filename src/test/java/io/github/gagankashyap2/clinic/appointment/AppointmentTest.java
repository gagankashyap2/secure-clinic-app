package io.github.gagankashyap2.clinic.appointment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import io.github.gagankashyap2.clinic.TestDatabase;
import io.github.gagankashyap2.clinic.TestClinicalCrypto;
import io.github.gagankashyap2.clinic.TestTokens;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** Slots and bookings over real HTTP against a real PostgreSQL. */
// Pinned: log levels set by another test class otherwise carry over within the same JVM.
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "logging.level.org.springframework.web=INFO")
@ExtendWith(OutputCaptureExtension.class)
class AppointmentTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final HttpClient HTTP = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    private static final Duration HALF_HOUR = Duration.ofMinutes(30);

    @LocalServerPort
    private int port;

    @Autowired
    private JdbcClient sql;

    @Autowired
    private DataSource dataSource;

    @Value("${spring.datasource.url}")
    private String url;

    private final Instant tomorrow = Instant.now().plus(Duration.ofDays(1)).truncatedTo(ChronoUnit.HOURS);
    private int slotCount;

    private record User(UUID id, String token) {
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        TestTokens.register(registry);
        TestDatabase.register(registry);
        TestClinicalCrypto.register(registry);
    }

    @BeforeEach
    void emptyTheTables() {
        TestDatabase.owner(url).sql("truncate notes, prescriptions, attachments, booking, slot").update();
    }

    // US-03: a doctor can change only their own slots.

    @Test
    void doctorsChangeOnlyTheirOwnSlots() {
        User doctor = doctor();
        User other = doctor();
        HttpResponse<String> published = call("POST", "/api/slots", doctor,
                "{\"start\":\"%s\",\"end\":\"%s\",\"doctorId\":\"%s\"}"
                        .formatted(tomorrow, tomorrow.plus(HALF_HOUR), other.id()));

        assertThat(published.statusCode()).isEqualTo(201);
        assertThat(text(published, "doctorId")).isEqualTo(doctor.id().toString());
        UUID slot = UUID.fromString(text(published, "id"));
        assertThat(ids(get("/api/doctor/slots", doctor))).containsExactly(slot);
        assertThat(ids(get("/api/doctor/slots", other))).isEmpty();
        assertSameAsMissing(call("DELETE", "/api/slots/" + slot, other, ""),
                call("DELETE", "/api/slots/" + UUID.randomUUID(), other, ""));
        assertThat(ids(get("/api/slots", patient()))).containsExactly(slot);
        assertThat(call("DELETE", "/api/slots/" + slot, doctor, "").statusCode()).isEqualTo(204);
    }

    // US-03: overlapping slots for one doctor are rejected.

    @Test
    void overlappingSlotsOfOneDoctorAreRejected() {
        User doctor = doctor();
        UUID first = id(publish(doctor, tomorrow, HALF_HOUR));

        for (Instant start : List.of(tomorrow, tomorrow.plusSeconds(15 * 60), tomorrow.minusSeconds(15 * 60))) {
            assertThat(publish(doctor, start, HALF_HOUR).statusCode()).isEqualTo(409);
        }
        assertThat(publish(doctor, tomorrow.minus(HALF_HOUR), HALF_HOUR).statusCode()).isEqualTo(201);
        assertThat(publish(doctor, tomorrow.plus(HALF_HOUR), HALF_HOUR).statusCode()).isEqualTo(201);
        assertThat(publish(doctor(), tomorrow, HALF_HOUR).statusCode()).isEqualTo(201);
        assertThatThrownBy(() -> insertSlot(doctor.id(), tomorrow.plusSeconds(60), tomorrow.plus(HALF_HOUR)))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("slot_no_overlap");

        assertThat(call("DELETE", "/api/slots/" + first, doctor, "").statusCode()).isEqualTo(204);
        assertThat(publish(doctor, tomorrow, HALF_HOUR).statusCode()).isEqualTo(201);
    }

    @Test
    void parallelOverlappingSlotsCreateExactlyOne() {
        User doctor = doctor();

        List<HttpResponse<String>> responses = inParallel(IntStream.range(0, 24)
                .<Supplier<HttpResponse<String>>>mapToObj(i -> () -> publish(doctor, tomorrow.plusSeconds(i), HALF_HOUR))
                .toList());

        assertOneCreatedAndTheRestConflicts(responses, 1);
        assertThat(count("select count(*) from slot")).isEqualTo(1);
    }

    @Test
    void slotTimesAreValidated() {
        User doctor = doctor();

        assertThat(publish(doctor, tomorrow, Duration.ofMinutes(14)).statusCode()).isEqualTo(400);
        assertThat(publish(doctor, tomorrow, Duration.ofMinutes(121)).statusCode()).isEqualTo(400);
        assertThat(publish(doctor, tomorrow, Duration.ofMinutes(-30)).statusCode()).isEqualTo(400);
        assertThat(publish(doctor, Instant.now().plus(Duration.ofDays(91)), HALF_HOUR).statusCode()).isEqualTo(400);
        assertThat(call("POST", "/api/slots", doctor, "{\"start\":\"" + tomorrow + "\"}").statusCode())
                .isEqualTo(400);
        assertThat(publish(doctor, Instant.now().minusSeconds(60), HALF_HOUR).statusCode()).isEqualTo(409);
        assertThat(publish(doctor, tomorrow, Duration.ofMinutes(15)).statusCode()).isEqualTo(201);
        assertThat(publish(doctor, tomorrow.plus(HALF_HOUR), Duration.ofMinutes(120)).statusCode()).isEqualTo(201);
        assertThat(publish(doctor, Instant.now().plus(Duration.ofDays(89)), HALF_HOUR).statusCode()).isEqualTo(201);
    }

    @Test
    void aSlotWithAnActiveBookingCannotBeRemoved() {
        User doctor = doctor();
        User patient = patient();
        UUID slot = slot(doctor);
        UUID booking = id(book(patient, slot));

        assertThat(call("DELETE", "/api/slots/" + slot, doctor, "").statusCode()).isEqualTo(409);
        assertThat(act(doctor, booking, "accept").statusCode()).isEqualTo(200);
        assertThat(call("DELETE", "/api/slots/" + slot, doctor, "").statusCode()).isEqualTo(409);
        assertThat(act(patient, booking, "cancel").statusCode()).isEqualTo(200);
        assertThat(call("DELETE", "/api/slots/" + slot, doctor, "").statusCode()).isEqualTo(204);

        assertThat(ids(get("/api/slots", patient))).isEmpty();
        assertThat(ids(get("/api/doctor/slots", doctor))).isEmpty();
        assertThat(book(patient, slot).statusCode()).isEqualTo(404);
        assertThat(call("DELETE", "/api/slots/" + slot, doctor, "").statusCode()).isEqualTo(404);
        assertThat(get("/api/bookings/" + booking, patient).statusCode()).isEqualTo(200);
    }

    @Test
    void removalAndBookingNeverBothSucceed() {
        User doctor = doctor();
        for (int attempt = 0; attempt < 20; attempt++) {
            UUID slot = slot(doctor);
            User patient = patient();

            List<HttpResponse<String>> responses = inParallel(List.of(
                    () -> call("DELETE", "/api/slots/" + slot, doctor, ""),
                    () -> book(patient, slot)));

            assertThat(responses.stream().map(HttpResponse::statusCode).toList())
                    .isIn(List.of(204, 404), List.of(409, 201));
        }
    }

    // US-04: concurrent requests for one slot produce exactly one booking.

    @Test
    void parallelPatientsGetExactlyOneBooking() {
        UUID slot = slot(doctor());
        List<User> patients = Stream.generate(this::patient).limit(24).toList();

        List<HttpResponse<String>> responses = inParallel(patients.stream()
                .<Supplier<HttpResponse<String>>>map(patient -> () -> book(patient, slot))
                .toList());

        assertOneCreatedAndTheRestConflicts(responses, 1);
        assertThat(count("select count(*) from booking")).isEqualTo(1);
    }

    @Test
    void theDatabaseRejectsASecondActiveBooking() {
        UUID slot = slot(doctor());
        assertThat(book(patient(), slot).statusCode()).isEqualTo(201);

        for (String status : List.of("REQUESTED", "ACCEPTED")) {
            assertThatThrownBy(() -> insertBooking(slot, UUID.randomUUID(), status))
                    .isInstanceOf(DataIntegrityViolationException.class)
                    .hasMessageContaining("booking_one_active_per_slot");
        }
        insertBooking(slot, UUID.randomUUID(), "CANCELLED");
    }

    // US-04: repeating a request with the same idempotency key creates no second booking.

    @Test
    void repeatingARequestCreatesNoSecondBooking() {
        User doctor = doctor();
        User patient = patient();
        UUID slot = slot(doctor);
        UUID otherSlot = slot(doctor);
        UUID key = UUID.randomUUID();
        UUID booking = id(book(patient, slot, key));

        HttpResponse<String> repeat = book(patient, slot, key);
        assertThat(repeat.statusCode()).isEqualTo(201);
        assertThat(id(repeat)).isEqualTo(booking);
        assertThat(book(patient, otherSlot, key).statusCode()).isEqualTo(422);
        assertThat(count("select count(*) from booking")).isEqualTo(1);

        assertThat(act(patient, booking, "cancel").statusCode()).isEqualTo(200);
        HttpResponse<String> late = book(patient, slot, key);
        assertThat(late.statusCode()).isEqualTo(201);
        assertThat(text(late, "status")).isEqualTo("CANCELLED");
        assertThat(count("select count(*) from booking")).isEqualTo(1);
        // A key belongs to one patient.
        assertThat(book(patient(), otherSlot, key).statusCode()).isEqualTo(201);
    }

    @Test
    void parallelRepeatsCreateOneBooking() {
        User patient = patient();
        UUID slot = slot(doctor());
        UUID key = UUID.randomUUID();

        List<HttpResponse<String>> responses = inParallel(
                Collections.nCopies(24, () -> book(patient, slot, key)));

        assertThat(responses).extracting(HttpResponse::statusCode).containsOnly(201);
        assertThat(responses.stream().map(this::id).distinct()).hasSize(1);
        assertThat(count("select count(*) from booking")).isEqualTo(1);
    }

    @Test
    void aFailedRequestDoesNotUseUpItsKey() {
        User doctor = doctor();
        UUID taken = slot(doctor);
        assertThat(book(patient(), taken).statusCode()).isEqualTo(201);
        User patient = patient();
        UUID key = UUID.randomUUID();

        assertThat(book(patient, taken, key).statusCode()).isEqualTo(409);
        assertThat(book(patient, slot(doctor), key).statusCode()).isEqualTo(201);
    }

    // US-04: a patient cannot see or cancel another patient's booking.

    @Test
    void patientsSeeAndCancelOnlyTheirOwnBookings() {
        User owner = patient();
        User other = patient();
        UUID booking = id(book(owner, slot(doctor())));

        assertSameAsMissing(get("/api/bookings/" + booking, other), get("/api/bookings/" + UUID.randomUUID(), other));
        assertSameAsMissing(act(other, booking, "cancel"), act(other, UUID.randomUUID(), "cancel"));
        assertThat(ids(get("/api/bookings", other))).isEmpty();
        assertThat(ids(get("/api/bookings", owner))).containsExactly(booking);
        assertThat(text(get("/api/bookings/" + booking, owner), "status")).isEqualTo("REQUESTED");
    }

    // US-04: a cancelled or refused slot can be booked again. US-05: a refused slot becomes available.

    @Test
    void cancelledAndRefusedSlotsAreListedAndBookableAgain() {
        User doctor = doctor();
        User patient = patient();
        UUID slot = slot(doctor);
        UUID cancelled = id(book(patient, slot));
        assertThat(ids(get("/api/slots", patient))).isEmpty();

        assertThat(act(patient, cancelled, "cancel").statusCode()).isEqualTo(200);
        assertThat(ids(get("/api/slots", patient))).containsExactly(slot);
        HttpResponse<String> again = book(patient, slot);
        assertThat(again.statusCode()).isEqualTo(201);

        assertThat(act(doctor, id(again), "refuse").statusCode()).isEqualTo(200);
        assertThat(ids(get("/api/slots", patient))).containsExactly(slot);
        assertThat(book(patient(), slot).statusCode()).isEqualTo(201);
    }

    // US-04: the number of active bookings per patient is limited.

    @Test
    void aFourthActiveBookingIsRefused() {
        User doctor = doctor();
        User patient = patient();
        // Past appointments do not count.
        for (int hour = 1; hour <= 3; hour++) {
            Instant start = Instant.now().minus(Duration.ofHours(hour * 2));
            insertBooking(insertSlot(doctor.id(), start, start.plus(HALF_HOUR)), patient.id(), "ACCEPTED");
        }
        UUID first = id(book(patient, slot(doctor)));
        assertThat(act(doctor, first, "accept").statusCode()).isEqualTo(200);
        assertThat(book(patient, slot(doctor)).statusCode()).isEqualTo(201);
        assertThat(book(patient, slot(doctor)).statusCode()).isEqualTo(201);

        UUID fourth = slot(doctor);
        assertThat(book(patient, fourth).statusCode()).isEqualTo(409);
        assertThat(act(patient, first, "cancel").statusCode()).isEqualTo(200);
        assertThat(book(patient, fourth).statusCode()).isEqualTo(201);
    }

    @Test
    void startedButUnfinishedAppointmentsCountTowardsTheLimit() {
        User patient = patient();
        for (int i = 0; i < 3; i++) {
            Instant start = Instant.now().minusSeconds(60);
            insertBooking(insertSlot(UUID.randomUUID(), start, start.plus(HALF_HOUR)), patient.id(), "ACCEPTED");
        }

        assertThat(book(patient, slot(doctor())).statusCode()).isEqualTo(409);
    }

    @Test
    void parallelRequestsCannotPassTheLimit() {
        User doctor = doctor();
        User patient = patient();
        List<UUID> slots = Stream.generate(() -> slot(doctor)).limit(16).toList();

        List<HttpResponse<String>> responses = inParallel(slots.stream()
                .<Supplier<HttpResponse<String>>>map(slot -> () -> book(patient, slot))
                .toList());

        assertOneCreatedAndTheRestConflicts(responses, 3);
        assertThat(count("select count(*) from booking")).isEqualTo(3);
    }

    // US-05: a doctor cannot act on another doctor's booking.

    @Test
    void doctorsActOnlyOnBookingsOfTheirOwnSlots() {
        User doctor = doctor();
        User other = doctor();
        UUID booking = id(book(patient(), slot(doctor)));

        for (String action : List.of("accept", "refuse")) {
            assertSameAsMissing(act(other, booking, action), act(other, UUID.randomUUID(), action));
        }
        assertThat(ids(get("/api/doctor/bookings", other))).isEmpty();
        HttpResponse<String> own = get("/api/doctor/bookings", doctor);
        assertThat(ids(own)).containsExactly(booking);
        assertThat(json(own).get(0).get("status").asString()).isEqualTo("REQUESTED");
    }

    @Test
    void onlyTheListedStatusChangesAreAllowed() {
        User doctor = doctor();
        User patient = patient();

        UUID accepted = id(book(patient, slot(doctor)));
        assertThat(text(act(doctor, accepted, "accept"), "status")).isEqualTo("ACCEPTED");
        assertThat(act(doctor, accepted, "accept").statusCode()).isEqualTo(409);
        assertThat(act(doctor, accepted, "refuse").statusCode()).isEqualTo(409);
        assertThat(text(act(patient, accepted, "cancel"), "status")).isEqualTo("CANCELLED");

        UUID refused = id(book(patient, slot(doctor)));
        assertThat(text(act(doctor, refused, "refuse"), "status")).isEqualTo("REFUSED");

        for (UUID closed : List.of(accepted, refused)) {
            assertThat(act(doctor, closed, "accept").statusCode()).isEqualTo(409);
            assertThat(act(doctor, closed, "refuse").statusCode()).isEqualTo(409);
            assertThat(act(patient, closed, "cancel").statusCode()).isEqualTo(409);
        }
    }

    @Test
    void startedSlotsAcceptNoBookingAndNoChange() {
        User doctor = doctor();
        User patient = patient();
        Instant start = Instant.now().minusSeconds(60);
        UUID free = insertSlot(doctor.id(), start, start.plus(HALF_HOUR));

        assertThat(ids(get("/api/slots", patient))).isEmpty();
        assertThat(book(patient, free).statusCode()).isEqualTo(409);

        UUID booking = insertBooking(free, patient.id(), "REQUESTED");
        assertThat(act(doctor, booking, "accept").statusCode()).isEqualTo(409);
        assertThat(act(doctor, booking, "refuse").statusCode()).isEqualTo(409);
        assertThat(act(patient, booking, "cancel").statusCode()).isEqualTo(409);
        assertThat(text(get("/api/bookings/" + booking, patient), "status")).isEqualTo("REQUESTED");
    }

    @Test
    void aStartedSlotCannotBeRemoved() {
        User doctor = doctor();
        Instant start = Instant.now().minusSeconds(60);
        UUID slot = insertSlot(doctor.id(), start, start.plus(HALF_HOUR));

        assertProblem(call("DELETE", "/api/slots/" + slot, doctor, ""), 409, "Slot has already started");
        assertThat(call("DELETE", "/api/slots/" + slot, doctor(), "").statusCode()).isEqualTo(404);
        assertThat(count("select count(*) from slot where status = 'OPEN'")).isEqualTo(1);
    }

    @Test
    void doctorsCanFilterBookingsByStatus() {
        User doctor = doctor();
        User patient = patient();
        UUID cancelled = id(book(patient, slot(doctor)));
        assertThat(act(patient, cancelled, "cancel").statusCode()).isEqualTo(200);
        UUID accepted = id(book(patient, slot(doctor)));
        assertThat(act(doctor, accepted, "accept").statusCode()).isEqualTo(200);
        UUID requested = id(book(patient, slot(doctor)));

        assertThat(ids(get("/api/doctor/bookings?status=REQUESTED", doctor))).containsExactly(requested);
        assertThat(ids(get("/api/doctor/bookings?status=ACCEPTED", doctor))).containsExactly(accepted);
        assertThat(ids(get("/api/doctor/bookings?status=REFUSED", doctor))).isEmpty();
        assertThat(ids(get("/api/doctor/bookings", doctor)))
                .containsExactlyInAnyOrder(requested, accepted, cancelled);
        assertThat(ids(get("/api/doctor/bookings?status=REQUESTED", doctor()))).isEmpty();
        HttpResponse<String> invalid = get("/api/doctor/bookings?status=marker-status", doctor);
        assertProblem(invalid, 400, "Invalid request");
        assertThat(invalid.body()).doesNotContain("marker-status");
    }

    @Test
    void errorsSayWhyAsProblemDetails() {
        User doctor = doctor();
        User patient = patient();
        UUID slot = slot(doctor);
        UUID key = UUID.randomUUID();
        UUID booking = id(book(patient, slot, key));

        assertProblem(book(patient(), slot), 409, "Conflicting request");
        assertProblem(book(patient, slot(doctor), key), 422, "Idempotency key was used for another slot");
        assertProblem(call("DELETE", "/api/slots/" + slot, doctor, ""), 409, "Slot has an active booking");
        assertProblem(act(doctor, booking, "accept"), 200, null);
        assertProblem(act(doctor, booking, "refuse"), 409, "Booking cannot change to this status");
        assertProblem(get("/api/bookings/" + UUID.randomUUID(), patient), 404, "No such booking");
        assertProblem(publish(doctor, tomorrow, Duration.ofMinutes(1)), 400, "Slot length or date is out of range");
        assertThat(book(patient, slot(doctor)).statusCode()).isEqualTo(201);
        assertThat(book(patient, slot(doctor)).statusCode()).isEqualTo(201);
        assertProblem(book(patient, slot(doctor)), 409, "Active booking limit reached");
        assertProblem(call("POST", "/api/slots", doctor, " ".repeat(16 * 1024 + 1)), 413,
                "Request body is too large");
    }

    /** The booking has to wait for the removal and then see its result. */
    @Test
    void bookingWaitsForARemovalInProgress() throws Exception {
        User patient = patient();
        UUID slot = slot(doctor());
        CompletableFuture<HttpResponse<String>> booking;

        try (Connection removal = dataSource.getConnection(); Statement statement = removal.createStatement()) {
            removal.setAutoCommit(false);
            statement.execute("update slot set status = 'REMOVED' where id = '" + slot + "'");
            booking = CompletableFuture.supplyAsync(() -> book(patient, slot));
            awaitBlockedSessions(1);
            removal.commit();
        }

        assertThat(booking.get(10, TimeUnit.SECONDS).statusCode()).isEqualTo(404);
        assertThat(count("select count(*) from booking")).isZero();
    }

    /** The removal has to wait for the booking and then see it. */
    @Test
    void removalWaitsForABookingInProgress() throws Exception {
        User doctor = doctor();
        UUID slot = slot(doctor);
        CompletableFuture<HttpResponse<String>> removal;

        try (Connection booking = dataSource.getConnection(); Statement statement = booking.createStatement()) {
            booking.setAutoCommit(false);
            statement.execute("select 1 from slot where id = '" + slot + "' for share");
            statement.execute("insert into booking values ('%s', '%s', '%s', 'REQUESTED', 0, '%s')"
                    .formatted(UUID.randomUUID(), slot, UUID.randomUUID(), UUID.randomUUID()));
            removal = CompletableFuture.supplyAsync(() -> call("DELETE", "/api/slots/" + slot, doctor, ""));
            awaitBlockedSessions(1);
            booking.commit();
        }

        assertThat(removal.get(10, TimeUnit.SECONDS).statusCode()).isEqualTo(409);
        assertThat(count("select count(*) from slot where status = 'OPEN'")).isEqualTo(1);
    }

    @Test
    void aLockThatStaysHeldIsAConflict() throws Exception {
        User patient = patient();
        UUID slot = slot(doctor());

        for (String lock : List.of("select 1 from slot where id = '" + slot + "' for update",
                "select pg_advisory_xact_lock(hashtextextended('" + patient.id() + "', 0))")) {
            try (Connection holder = dataSource.getConnection(); Statement statement = holder.createStatement()) {
                holder.setAutoCommit(false);
                statement.execute(lock);

                HttpResponse<String> response = CompletableFuture.supplyAsync(() -> book(patient, slot))
                        .get(15, TimeUnit.SECONDS);

                assertProblem(response, 409, "Conflicting request");
                holder.rollback();
            }
        }
        assertThat(count("select count(*) from booking")).isZero();
    }

    @Test
    void anExhaustedConnectionPoolGivesServiceUnavailable(CapturedOutput output) throws Exception {
        User patient = patient();
        UUID slot = slot(doctor());
        List<Connection> held = new ArrayList<>();
        try {
            int size = dataSource.unwrap(HikariDataSource.class).getMaximumPoolSize();
            while (held.size() < size) {
                held.add(dataSource.getConnection());
            }

            // One request opens a transaction, the other runs a query without one.
            assertProblem(book(patient, slot), 503, "Service temporarily unavailable");
            assertProblem(get("/api/slots", patient), 503, "Service temporarily unavailable");
        } finally {
            for (Connection connection : held) {
                connection.close();
            }
        }
        assertThat(output.getAll()).doesNotContain("\tat ");
    }

    @Test
    void formBodiesOver16KilobytesAreRejected() {
        String form = "a=" + "x".repeat(16 * 1024);

        assertThat(send(request("/api/slots/" + UUID.randomUUID(), doctor())
                .header("Content-Type", "application/x-www-form-urlencoded")
                .method("DELETE", HttpRequest.BodyPublishers.ofString(form))).statusCode()).isEqualTo(413);
        assertThat(send(request("/api/admin/users/" + UUID.randomUUID() + "/enabled", user("ADMIN"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .method("PUT", HttpRequest.BodyPublishers.ofString(form))).statusCode()).isEqualTo(413);
    }

    /** The body is announced but never sent, so an answer proves the server did not wait to read it. */
    @Test
    void formBodiesAreNotReadBeforeAuthentication() throws IOException {
        for (String requestLine : List.of("DELETE /api/slots/" + UUID.randomUUID(),
                "PUT /api/admin/users/" + UUID.randomUUID() + "/enabled",
                "PATCH /api/slots/" + UUID.randomUUID())) {
            try (Socket socket = new Socket("localhost", port)) {
                socket.setSoTimeout(10_000);
                socket.getOutputStream().write((requestLine + " HTTP/1.1\r\nHost: localhost\r\n"
                        + "Content-Type: application/x-www-form-urlencoded\r\nContent-Length: 10000000\r\n\r\na=")
                        .getBytes(StandardCharsets.US_ASCII));

                BufferedReader response = new BufferedReader(
                        new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));

                assertThat(response.readLine()).startsWith("HTTP/1.1 401");
            }
        }
    }

    @Test
    void multipartRequestsAreNeverServerErrors() {
        User doctor = doctor();
        User patient = patient();
        UUID slot = slot(doctor);
        UUID booking = id(book(patient, slot));

        assertThat(multipart("POST", "/api/slots", doctor).statusCode()).isEqualTo(415);
        assertThat(multipart("POST", "/api/bookings", patient).statusCode()).isEqualTo(415);
        // These take no body, so it is ignored.
        assertThat(multipart("POST", "/api/bookings/" + booking + "/accept", doctor).statusCode()).isEqualTo(200);
        assertThat(multipart("POST", "/api/bookings/" + booking + "/cancel", patient).statusCode()).isEqualTo(200);
        assertThat(multipart("DELETE", "/api/slots/" + slot, doctor).statusCode()).isEqualTo(204);
        for (String type : List.of("multipart/form-data", "multipart/mixed", "multipart/related; boundary=")) {
            assertThat(send(request("/api/slots", doctor)
                    .header("Content-Type", type)
                    .POST(HttpRequest.BodyPublishers.ofString("not a multipart body"))).statusCode())
                    .as(type)
                    .isEqualTo(415);
        }
    }

    /** Both requests read the same version before either may write: the optimistic lock decides. */
    @Test
    void simultaneousAcceptAndCancelLetOnlyOneWin() throws Exception {
        User doctor = doctor();
        User patient = patient();
        UUID booking = id(book(patient, slot(doctor)));
        CompletableFuture<HttpResponse<String>> accept;
        CompletableFuture<HttpResponse<String>> cancel;

        try (Connection blocker = dataSource.getConnection(); Statement statement = blocker.createStatement()) {
            blocker.setAutoCommit(false);
            statement.execute("select 1 from booking where id = '" + booking + "' for update");
            accept = CompletableFuture.supplyAsync(() -> act(doctor, booking, "accept"));
            cancel = CompletableFuture.supplyAsync(() -> act(patient, booking, "cancel"));
            awaitBlockedSessions(2);
            blocker.rollback();
        }

        int accepted = accept.get(10, TimeUnit.SECONDS).statusCode();
        int cancelled = cancel.get(10, TimeUnit.SECONDS).statusCode();
        assertThat(List.of(accepted, cancelled)).containsExactlyInAnyOrder(200, 409);
        assertThat(text(get("/api/bookings/" + booking, patient), "status"))
                .isEqualTo(accepted == 200 ? "ACCEPTED" : "CANCELLED");
    }

    /**
     * A gate stops the request after it took the patient lock. The other session then queues for that
     * lock while holding the slot, so the request's next step closes the cycle, however slow this thread is.
     */
    @Test
    void aDeadlockIsAConflictNotAServerError(CapturedOutput output) throws Exception {
        User patient = patient();
        UUID slot = slot(doctor());
        CompletableFuture<HttpResponse<String>> booking;

        // Both need rights the application does not have.
        DataSource owner = TestDatabase.ownerDataSource(url);
        try (Connection gate = owner.getConnection(); Statement closed = gate.createStatement();
                Connection other = owner.getConnection(); Statement statement = other.createStatement()) {
            gate.setAutoCommit(false);
            other.setAutoCommit(false);
            closed.execute("lock table booking in access exclusive mode");
            // Only the request may notice the deadlock, so it is the one PostgreSQL aborts.
            statement.execute("set local deadlock_timeout = '30s'");
            statement.execute("set local lock_timeout = 0");
            statement.execute("select 1 from slot where id = '" + slot + "' for update");
            booking = CompletableFuture.supplyAsync(() -> book(patient, slot));
            awaitBlockedSessions(1);
            CompletableFuture<Void> queued = CompletableFuture.runAsync(() -> execute(statement,
                    "select pg_advisory_xact_lock(hashtextextended('" + patient.id() + "', 0))"));
            awaitBlockedSessions(2);
            gate.rollback();
            queued.get(10, TimeUnit.SECONDS);
            other.rollback();
        }

        assertThat(booking.get(10, TimeUnit.SECONDS).statusCode()).isEqualTo(409);
        assertThat(output.getAll()).contains("deadlock detected");
        assertThat(count("select count(*) from booking")).isZero();
    }

    @Test
    void rejectedValuesAreNeitherReturnedNorLogged(CapturedOutput output) {
        User doctor = doctor();
        User patient = patient();
        UUID slot = slot(doctor);
        String newBooking = "{\"slotId\":\"" + slot + "\"}";

        List<HttpResponse<String>> invalid = List.of(
                call("POST", "/api/slots", doctor, "{\"start\":\"marker-start\",\"end\":\"" + tomorrow + "\"}"),
                call("POST", "/api/bookings", patient, "{\"slotId\":\"marker-slot\"}",
                        "Idempotency-Key", UUID.randomUUID().toString()),
                call("POST", "/api/bookings", patient, newBooking, "Idempotency-Key", "marker-key"),
                call("POST", "/api/bookings", patient, newBooking),
                get("/api/bookings/marker-id", patient),
                get("/api/slots?size=marker-size", patient),
                get("/api/slots?page=-7777777", patient));
        HttpResponse<String> wrongType = send(request("/api/slots", doctor)
                .header("Content-Type", "text/marker-type")
                .POST(HttpRequest.BodyPublishers.ofString("{}")));

        assertThat(invalid).extracting(HttpResponse::statusCode).containsOnly(400);
        assertThat(wrongType.statusCode()).isEqualTo(415);
        assertThat(Stream.concat(invalid.stream(), Stream.of(wrongType)).map(HttpResponse::body))
                .noneMatch(body -> body.contains("marker-") || body.contains("7777777"));

        // Rows the database rejects: its error detail would quote their values.
        assertThat(publish(doctor, tomorrow.plus(Duration.ofHours(1)), HALF_HOUR).statusCode()).isEqualTo(409);
        assertThat(book(patient, slot).statusCode()).isEqualTo(201);
        assertThat(book(patient(), slot).statusCode()).isEqualTo(409);
        assertThat(output.getAll())
                .doesNotContain("marker-", "7777777", "Failed to convert", "Key (", "Failing row");
    }

    @Test
    void listsReturnAtMostFiftyEntries() {
        UUID doctor = UUID.randomUUID();
        for (int i = 0; i < 51; i++) {
            Instant start = tomorrow.plus(Duration.ofHours(i));
            insertSlot(doctor, start, start.plus(HALF_HOUR));
        }
        User patient = patient();

        assertThat(ids(get("/api/slots", patient))).hasSize(50);
        assertThat(ids(get("/api/slots?page=1", patient))).hasSize(1);
        assertThat(ids(get("/api/slots?size=2", patient))).hasSize(2);
        for (String query : List.of("size=51", "size=0", "page=-1", "page=10001")) {
            assertThat(get("/api/slots?" + query, patient).statusCode()).isEqualTo(400);
        }
    }

    @Test
    void bodiesOver16KilobytesAreRejected() {
        User doctor = doctor();
        String slot = "{\"start\":\"%s\",\"end\":\"%s\"}".formatted(tomorrow, tomorrow.plus(HALF_HOUR));
        String largest = slot + " ".repeat(16 * 1024 - slot.length());
        byte[] tooLarge = (largest + " ").getBytes(StandardCharsets.UTF_8);

        assertThat(call("POST", "/api/slots", doctor, largest + " ").statusCode()).isEqualTo(413);
        // No Content-Length: the body is sent in chunks.
        assertThat(send(request("/api/slots", doctor)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(tooLarge))))
                .statusCode()).isEqualTo(413);
        assertThat(count("select count(*) from slot")).isZero();
        assertThat(call("POST", "/api/slots", doctor, largest).statusCode()).isEqualTo(201);
    }

    private HttpResponse<String> multipart(String method, String path, User user) {
        return send(request(path, user)
                .header("Content-Type", "multipart/form-data; boundary=part")
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .method(method, HttpRequest.BodyPublishers.ofString(
                        "--part\r\nContent-Disposition: form-data; name=\"a\"\r\n\r\nb\r\n--part--\r\n")));
    }

    private static void execute(Statement statement, String query) {
        try {
            statement.execute(query);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A success when {@code detail} is null, otherwise a problem detail with that reason. */
    private static void assertProblem(HttpResponse<String> response, int status, String detail) {
        assertThat(response.statusCode()).isEqualTo(status);
        if (detail != null) {
            assertThat(response.headers().firstValue("Content-Type")).hasValueSatisfying(
                    type -> assertThat(type).startsWith("application/problem+json"));
            assertThat(text(response, "detail")).isEqualTo(detail);
            assertThat(json(response).get("status").asInt()).isEqualTo(status);
        }
    }

    private User doctor() {
        return user("DOCTOR");
    }

    private User patient() {
        return user("PATIENT");
    }

    private static User user(String role) {
        UUID id = UUID.randomUUID();
        return new User(id, TestTokens.sign(TestTokens.claims(id, role).build()));
    }

    /** A new future slot that overlaps no earlier one. */
    private UUID slot(User doctor) {
        return id(publish(doctor, tomorrow.plus(Duration.ofHours(++slotCount)), HALF_HOUR));
    }

    private HttpResponse<String> publish(User doctor, Instant start, Duration length) {
        return call("POST", "/api/slots", doctor,
                "{\"start\":\"%s\",\"end\":\"%s\"}".formatted(start, start.plus(length)));
    }

    private HttpResponse<String> book(User patient, UUID slot) {
        return book(patient, slot, UUID.randomUUID());
    }

    private HttpResponse<String> book(User patient, UUID slot, UUID key) {
        return call("POST", "/api/bookings", patient, "{\"slotId\":\"" + slot + "\"}",
                "Idempotency-Key", key.toString());
    }

    private HttpResponse<String> act(User user, UUID booking, String action) {
        return call("POST", "/api/bookings/" + booking + "/" + action, user, "");
    }

    private HttpResponse<String> get(String path, User user) {
        return call("GET", path, user, "");
    }

    private HttpResponse<String> call(String method, String path, User user, String body, String... headers) {
        HttpRequest.Builder request = request(path, user)
                .header("Content-Type", "application/json")
                .method(method, HttpRequest.BodyPublishers.ofString(body));
        if (headers.length > 0) {
            request.headers(headers);
        }
        return send(request);
    }

    private HttpRequest.Builder request(String path, User user) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .timeout(Duration.ofSeconds(60))
                .header("Authorization", "Bearer " + user.token());
    }

    private static HttpResponse<String> send(HttpRequest.Builder request) {
        try {
            return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /** Starts one thread per request and releases them together. */
    private static List<HttpResponse<String>> inParallel(List<Supplier<HttpResponse<String>>> requests) {
        CountDownLatch ready = new CountDownLatch(requests.size());
        CountDownLatch release = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(requests.size())) {
            List<Future<HttpResponse<String>>> pending = requests.stream()
                    .map(request -> executor.submit(() -> {
                        ready.countDown();
                        release.await();
                        return request.get();
                    }))
                    .toList();
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            release.countDown();
            List<HttpResponse<String>> responses = new ArrayList<>();
            for (Future<HttpResponse<String>> response : pending) {
                responses.add(response.get());
            }
            return responses;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        } catch (ExecutionException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void assertOneCreatedAndTheRestConflicts(List<HttpResponse<String>> responses, int created) {
        List<Integer> expected = new ArrayList<>(Collections.nCopies(created, 201));
        expected.addAll(Collections.nCopies(responses.size() - created, 409));
        assertThat(responses).extracting(HttpResponse::statusCode).containsExactlyInAnyOrderElementsOf(expected);
    }

    private void awaitBlockedSessions(int sessions) throws InterruptedException {
        Instant deadline = Instant.now().plusSeconds(10);
        JdbcClient owner = TestDatabase.owner(url);
        while (owner.sql("select count(*) from pg_stat_activity "
                + "where datname = current_database() and wait_event_type = 'Lock'")
                .query(Long.class)
                .single() < sessions) {
            assertThat(Instant.now()).isBefore(deadline);
            Thread.sleep(20);
        }
    }

    /** Someone else's resource is answered exactly like one that does not exist. */
    private static void assertSameAsMissing(HttpResponse<String> others, HttpResponse<String> missing) {
        assertThat(others.statusCode()).isEqualTo(404);
        assertThat(missing.statusCode()).isEqualTo(404);
        assertThat(withoutRequestDetails(others)).isEqualTo(withoutRequestDetails(missing));
    }

    private static JsonNode withoutRequestDetails(HttpResponse<String> response) {
        ObjectNode body = (ObjectNode) json(response);
        body.remove("instance");
        return body;
    }

    private UUID insertSlot(UUID doctor, Instant start, Instant end) {
        UUID id = UUID.randomUUID();
        sql.sql("insert into slot values (?, ?, ?::timestamptz, ?::timestamptz, 'OPEN')")
                .params(id, doctor, start.toString(), end.toString())
                .update();
        return id;
    }

    private UUID insertBooking(UUID slot, UUID patient, String status) {
        UUID id = UUID.randomUUID();
        sql.sql("insert into booking values (?, ?, ?, ?, 0, ?)")
                .params(id, slot, patient, status, UUID.randomUUID())
                .update();
        return id;
    }

    private long count(String query) {
        return sql.sql(query).query(Long.class).single();
    }

    private static JsonNode json(HttpResponse<String> response) {
        return JSON.readTree(response.body());
    }

    private static String text(HttpResponse<String> response, String field) {
        return json(response).get(field).asString();
    }

    private UUID id(HttpResponse<String> response) {
        assertThat(response.statusCode()).isEqualTo(201);
        return UUID.fromString(text(response, "id"));
    }

    private static List<UUID> ids(HttpResponse<String> list) {
        assertThat(list.statusCode()).isEqualTo(200);
        List<UUID> ids = new ArrayList<>();
        json(list).forEach(entry -> ids.add(UUID.fromString(entry.get("id").asString())));
        return ids;
    }
}
