package io.github.gagankashyap2.clinic.record;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.gagankashyap2.clinic.TestClinicalCrypto;
import io.github.gagankashyap2.clinic.TestDatabase;
import io.github.gagankashyap2.clinic.TestTokens;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

/** US-09: a patient grants and revokes a doctor's access. */
// Pinned: log levels set by another test class otherwise carry over within the same JVM.
@SpringBootTest(properties = "logging.level.org.springframework.web=INFO")
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class ConsentTest extends AccessTestBase {

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        TestTokens.register(registry);
        TestDatabase.registerNew(registry);
        TestClinicalCrypto.register(registry);
    }

    // US-09: a doctor without a grant gets 403.

    @Test
    void aDoctorWithoutAGrantIsRefusedEverywhere() {
        UUID note = created(postNote("consent-marker"));
        UUID prescription = created(postPrescription("consent-marker"));
        UUID otherDoctor = UUID.randomUUID();
        // Neither a grant by someone else nor a grant to someone else counts.
        owner().sql("insert into consent values (:patient, :doctor, now())")
                .param("patient", UUID.randomUUID())
                .param("doctor", doctor)
                .update();
        assertThat(grant(otherDoctor)).hasStatus(204);

        for (String path : doctorReads(note, prescription)) {
            assertRefused(get(doctor, "DOCTOR", path));
        }
        // Consent is checked before the record, so a missing one looks the same.
        for (String path : doctorReads(UUID.randomUUID(), UUID.randomUUID())) {
            assertRefused(get(doctor, "DOCTOR", path));
        }
        // Writing needs no consent, only the accepted appointment.
        assertThat(postNote("written-without-consent")).hasStatus(201);

        assertThat(grant(doctor)).hasStatus(204);
        for (String path : doctorReads(note, prescription)) {
            assertThat(get(doctor, "DOCTOR", path)).hasStatusOk().bodyText().contains("consent-marker");
        }
        for (String path : doctorReads(UUID.randomUUID(), UUID.randomUUID())) {
            if (path.matches(".*/(notes|prescriptions)/.*")) {
                assertThat(get(doctor, "DOCTOR", path)).hasStatus(404);
            }
        }
    }

    @Test
    void aGrantCoversOnlyThatPatientsRecords() {
        UUID otherPatient = UUID.randomUUID();
        UUID theirAppointment = ClinicalFixtures.appointment(sql, doctor, otherPatient, "ACCEPTED");
        UUID theirs = created(post(doctor, "DOCTOR", "/api/notes", UUID.randomUUID(),
                ClinicalFixtures.noteRequest(otherPatient, theirAppointment, "other-patient-marker")));
        assertThat(grant(doctor)).hasStatus(204);

        assertThat(get(doctor, "DOCTOR", "/api/doctor/patients/" + patient + "/notes/" + theirs))
                .hasStatus(404).bodyText().doesNotContain("other-patient-marker");
        assertThat(get(doctor, "DOCTOR", "/api/doctor/patients/" + patient + "/notes"))
                .hasStatusOk().bodyText().isEqualTo("[]");
        assertRefused(get(doctor, "DOCTOR", "/api/doctor/patients/" + otherPatient + "/notes/" + theirs));
    }

    // US-09: revoking takes effect on the next request.

    @Test
    void revokingAppliesToTheNextRequest() {
        UUID note = created(postNote("revoke-marker"));
        UUID prescription = created(postPrescription("revoke-marker"));
        assertThat(grant(doctor)).hasStatus(204);
        assertThat(grant(doctor)).hasStatus(204);
        assertThat(get(patient, "PATIENT", "/api/consents")).hasStatusOk().bodyJson()
                .extractingPath("$[*].doctorId").asArray().containsExactly(doctor.toString());
        for (String path : doctorReads(note, prescription)) {
            assertThat(get(doctor, "DOCTOR", path)).hasStatusOk();
        }

        assertThat(revoke(doctor)).hasStatus(204);

        for (String path : doctorReads(note, prescription)) {
            assertRefused(get(doctor, "DOCTOR", path));
        }
        assertThat(get(patient, "PATIENT", "/api/consents")).hasStatusOk().bodyText().isEqualTo("[]");
        assertThat(revoke(doctor)).hasStatus(204);
    }

    /** The grant is share-locked: a revocation under way is waited for and then seen. */
    @Test
    void aReadWaitsForARevocationUnderWay() throws Exception {
        UUID note = created(postNote("waiting-marker"));
        assertThat(grant(doctor)).hasStatus(204);

        try (ExecutorService executor = Executors.newSingleThreadExecutor();
                Connection revocation = TestDatabase.ownerDataSource(url).getConnection();
                Statement statement = revocation.createStatement()) {
            revocation.setAutoCommit(false);
            statement.executeUpdate("delete from consent");
            Future<MvcTestResult> read = executor.submit(
                    () -> get(doctor, "DOCTOR", "/api/doctor/patients/" + patient + "/notes/" + note));
            awaitBlocked(1, List.of(read));
            revocation.commit();

            assertRefused(read.get());
        }
    }

    /** And the reverse: the revocation waits for a read that already has the grant. */
    @Test
    void aRevocationWaitsForAReadUnderWay() throws Exception {
        UUID note = created(postNote("holding-marker"));
        assertThat(grant(doctor)).hasStatus(204);

        try (ExecutorService executor = Executors.newFixedThreadPool(2);
                Connection gate = TestDatabase.ownerDataSource(url).getConnection();
                Statement statement = gate.createStatement()) {
            // Holds the read between its consent check and its commit.
            gate.setAutoCommit(false);
            statement.execute("lock table audit_log in exclusive mode");
            Future<MvcTestResult> read = executor.submit(
                    () -> get(doctor, "DOCTOR", "/api/doctor/patients/" + patient + "/notes/" + note));
            awaitBlocked(1, List.of(read));
            // A revocation through the API also waits for the audit lock the read holds, so that alone
            // proves nothing. Deleting the row directly waits only if the read locked the grant.
            try (Connection other = TestDatabase.ownerDataSource(url).getConnection();
                    Statement delete = other.createStatement()) {
                delete.execute("set lock_timeout = '500ms'");
                assertThatThrownBy(() -> delete.executeUpdate("delete from consent"))
                        .hasMessageContaining("lock timeout");
            }
            Future<MvcTestResult> revocation = executor.submit(() -> revoke(doctor));
            awaitBlocked(2, List.of(read, revocation));
            assertThat(revocation.isDone()).isFalse();
            gate.rollback();

            assertThat(read.get()).hasStatusOk();
            assertThat(revocation.get()).hasStatus(204);
        }
        assertThat(entries()).extracting(Entry::action)
                .containsExactly("NOTE_WRITE", "CONSENT_GRANT", "NOTE_READ", "CONSENT_REVOKE");
    }

    /** Reads, writes, grants and revocations at once: no deadlock, no lost or broken entry. */
    @Test
    void concurrentAccessKeepsOneUnbrokenChain() throws Exception {
        UUID note = created(postNote("concurrent-marker"));
        assertThat(grant(doctor)).hasStatus(204);
        UUID key = UUID.randomUUID();
        String request = ClinicalFixtures.noteRequest(patient, appointment, "concurrent");
        List<Future<MvcTestResult>> results = new ArrayList<>();
        try (ExecutorService executor = Executors.newFixedThreadPool(8)) {
            for (int i = 0; i < 12; i++) {
                results.add(executor.submit(
                        () -> get(doctor, "DOCTOR", "/api/doctor/patients/" + patient + "/notes/" + note)));
                results.add(executor.submit(() -> post(doctor, "DOCTOR", "/api/notes", key, request)));
                results.add(executor.submit(() -> get(patient, "PATIENT", "/api/notes")));
                results.add(executor.submit(() -> i() % 2 == 0 ? grant(doctor) : revoke(doctor)));
                results.add(executor.submit(
                        () -> post(admin, "ADMIN", "/api/admin/clinical-records/rotate", key, "")));
            }
            for (Future<MvcTestResult> result : results) {
                assertThat(result.get().getResponse().getStatus()).isIn(200, 201, 204, 403);
            }
        }

        assertThat(get(admin, "ADMIN", "/api/admin/audit/verify")).hasStatusOk().bodyJson()
                .extractingPath("$.valid").isEqualTo(true);
        assertThat(head()).isEqualTo(newestEntryAsHead());
    }

    private int turn;

    private synchronized int i() {
        return turn++;
    }

    private static void assertRefused(MvcTestResult result) {
        assertThat(result).hasStatus(403).bodyJson().extractingPath("$.detail").isEqualTo("No consent");
        assertThat(result).bodyText().doesNotContain("-marker");
    }
}
