package io.github.gagankashyap2.clinic.record;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.gagankashyap2.clinic.SecureClinicApplication;
import io.github.gagankashyap2.clinic.TestClinicalCrypto;
import io.github.gagankashyap2.clinic.TestDatabase;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;

/** A missing or wrong key-encryption key stops the application from starting. */
class ClinicalKeyCheckTest {

    private static final String ONE = TestClinicalCrypto.encodedVersionOneKey();
    private static final String TWO = TestClinicalCrypto.encodedVersionTwoKey();
    private static final String MISSING = "A clinical KEK used by stored records is missing or unverifiable";
    private static final String WRONG = "A configured clinical KEK does not match its stored check value";

    private final String database = TestDatabase.newDatabase();

    @ParameterizedTest
    @ValueSource(strings = {"notes", "prescriptions", "break_glass", "attachments"})
    void aMissingKeyUsedByRecordsStopsStartup(String type) {
        try (var context = start(2, keyring(ONE, TWO))) {
            store(context, type);
        }

        assertStops(1, keyring(ONE, null), MISSING);
        start(2, keyring(ONE, TWO)).close();
    }

    @Test
    void replacedKeyBytesStopStartup() {
        start(1, keyring(ONE, null)).close();

        assertStops(1, keyring(randomKey(), null), WRONG);
        assertStops(2, keyring(randomKey(), TWO), WRONG);
        start(1, keyring(ONE, null)).close();
    }

    @Test
    void aKeyInUseWithoutItsCheckValueStopsStartup() {
        try (var context = start(1, keyring(ONE, null))) {
            store(context, "notes");
            TestDatabase.owner(database).sql("delete from clinical_key_check").update();
        }

        assertStops(1, keyring(ONE, null), MISSING);
    }

    @Test
    void aRetiredKeyNoRecordUsesCanBeRemoved() {
        start(1, keyring(ONE, TWO)).close();
        start(2, keyring(null, TWO)).close();
    }

    @Test
    void instancesStartingAtOnceAgreeOnOneKeyPerVersion() throws Exception {
        try (var context = start(1, keyring(ONE, null))) {
            JdbcClient sql = context.getBean(JdbcClient.class);
            DataSource dataSource = context.getBean(DataSource.class);
            byte[] key = TestClinicalCrypto.keyBytes().get(2);

            // The other instance's check value is inserted but not yet committed when this one looks.
            raceFirstStart(sql, dataSource, 7, key, new EnvironmentKeyProvider(7, Map.of(7, key))).get();
            Future<?> loser = raceFirstStart(sql, dataSource, 8, key,
                    new EnvironmentKeyProvider(8, Map.of(8, TestClinicalCrypto.keyBytes().get(1))));
            assertThatThrownBy(loser::get).hasRootCauseMessage(WRONG);
        }
    }

    private static Future<?> raceFirstStart(JdbcClient sql, DataSource dataSource, int version, byte[] winner,
            KeyProvider starting) throws Exception {
        EncryptedField check = new EnvironmentKeyProvider(version, Map.of(version, winner)).wrap(version,
                "clinic-kek-check".getBytes(StandardCharsets.UTF_8),
                ("clinic-kek-check:v1\n" + version).getBytes(StandardCharsets.UTF_8));
        try (ExecutorService executor = Executors.newSingleThreadExecutor();
                Connection other = dataSource.getConnection();
                PreparedStatement insert = other.prepareStatement(
                        "insert into clinical_key_check (key_version, nonce, ciphertext) values (?, ?, ?)")) {
            other.setAutoCommit(false);
            insert.setInt(1, version);
            insert.setBytes(2, check.nonce());
            insert.setBytes(3, check.ciphertext());
            insert.executeUpdate();
            Future<?> start = executor.submit(() -> ClinicalKeyCheck.verify(sql, starting));
            Instant deadline = Instant.now().plusSeconds(2);
            while (!start.isDone() && Instant.now().isBefore(deadline)
                    && sql.sql("select count(*) from pg_stat_activity "
                                    + "where datname = current_database() and wait_event_type = 'Lock'")
                            .query(Integer.class)
                            .single() == 0) {
                Thread.sleep(20);
            }
            other.commit();
            return start;
        }
    }

    private static void store(ConfigurableApplicationContext context, String type) {
        JdbcClient sql = context.getBean(JdbcClient.class);
        ClinicalRecordCrypto crypto = context.getBean(ClinicalRecordCrypto.class);
        UUID doctor = UUID.randomUUID();
        UUID patient = UUID.randomUUID();
        UUID id = UUID.randomUUID();
        UUID appointment = ClinicalFixtures.appointment(sql, doctor, patient, "ACCEPTED");
        if (type.equals("break_glass")) {
            sql.sql("insert into break_glass values (:id, :patient, :admin, now(), 2, '', '', '', '')")
                    .param("id", id)
                    .param("patient", patient)
                    .param("admin", UUID.randomUUID())
                    .update();
        } else if (type.equals("attachments")) {
            var envelope = crypto.encryptContent(RecordType.ATTACHMENT, id, patient, new byte[] {1});
            context.getBean(AttachmentRepository.class).saveAndFlush(new Attachment(id, patient, doctor, appointment,
                    UUID.randomUUID(), Instant.now(), envelope, FileType.PDF, 1));
        } else if (type.equals("notes")) {
            var envelope = crypto.encrypt(RecordType.NOTE, id, patient, Map.of("content", "synthetic"));
            context.getBean(NoteRepository.class).saveAndFlush(
                    new Note(id, patient, doctor, appointment, UUID.randomUUID(), Instant.now(), envelope));
        } else {
            var envelope = crypto.encrypt(RecordType.PRESCRIPTION, id, patient,
                    Map.of("medication", "synthetic", "dose", "synthetic", "instructions", "synthetic"));
            context.getBean(PrescriptionRepository.class).saveAndFlush(
                    new Prescription(id, patient, doctor, appointment, UUID.randomUUID(), Instant.now(), envelope));
        }
    }

    private void assertStops(int activeVersion, String keys, String reason) {
        assertThatThrownBy(() -> start(activeVersion, keys).close()).hasRootCauseMessage(reason);
    }

    private ConfigurableApplicationContext start(int activeVersion, String keys) {
        return new SpringApplicationBuilder(SecureClinicApplication.class).run(
                "--server.port=0",
                "--management.server.port=0",
                "--spring.datasource.url=" + database,
                "--spring.datasource.username=" + TestDatabase.username(),
                "--spring.datasource.password=" + TestDatabase.password(),
                "--clinic.audit.head-file=" + TestDatabase.headFile(database),
                "--clinic.crypto.active-version=" + activeVersion,
                "--clinic.crypto.keys-json=" + keys);
    }

    private static String keyring(String one, String two) {
        String first = one == null ? "" : "\"1\":\"" + one + "\"";
        String second = two == null ? "" : "\"2\":\"" + two + "\"";
        return "{" + first + (one == null || two == null ? "" : ",") + second + "}";
    }

    private static String randomKey() {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        return Base64.getEncoder().encodeToString(key);
    }
}
