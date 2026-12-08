package io.github.gagankashyap2.clinic.audit;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.gagankashyap2.clinic.SecureClinicApplication;
import io.github.gagankashyap2.clinic.TestClinicalCrypto;
import io.github.gagankashyap2.clinic.TestDatabase;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;

/** The running application writes counted denials by itself: when the time ends and when it shuts down. */
class DenialSummaryTest {

    private final String database = TestDatabase.newDatabase();

    @Test
    void theCountIsWrittenWhenTheWindowEnds() throws InterruptedException {
        try (ConfigurableApplicationContext context = start("1s")) {
            deny(context, 3);

            Instant deadline = Instant.now().plusSeconds(15);
            while (counts().size() < 2 && Instant.now().isBefore(deadline)) {
                Thread.sleep(100);
            }

            assertThat(counts()).containsExactly(1L, 2L);
        }
    }

    @Test
    void aGracefulShutdownWritesTheCount() {
        try (ConfigurableApplicationContext context = start("1h")) {
            deny(context, 5);
            assertThat(counts()).containsExactly(1L);
        }

        assertThat(counts()).containsExactly(1L, 4L);
    }

    private static void deny(ConfigurableApplicationContext context, int times) {
        UUID patient = UUID.randomUUID();
        DenialRecorder denials = context.getBean(DenialRecorder.class);
        for (int i = 0; i < times; i++) {
            denials.record(AuditAction.NOTE_LIST, patient, null, "ROLE");
        }
    }

    private List<Long> counts() {
        JdbcClient sql = TestDatabase.owner(database);
        return sql.sql("select occurrences from audit_log order by sequence").query(Long.class).list();
    }

    private ConfigurableApplicationContext start(String window) {
        return new SpringApplicationBuilder(SecureClinicApplication.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + database,
                "--spring.datasource.username=" + TestDatabase.username(),
                "--spring.datasource.password=" + TestDatabase.password(),
                "--clinic.audit.head-file=" + TestDatabase.headFile(database),
                "--clinic.audit.denial-window=" + window,
                "--clinic.crypto.active-version=1",
                "--clinic.crypto.keys-json={\"1\":\"" + TestClinicalCrypto.encodedVersionOneKey() + "\"}");
    }
}
