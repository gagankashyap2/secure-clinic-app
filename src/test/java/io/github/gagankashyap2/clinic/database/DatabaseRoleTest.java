package io.github.gagankashyap2.clinic.database;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.gagankashyap2.clinic.SecureClinicApplication;
import io.github.gagankashyap2.clinic.TestClinicalCrypto;
import io.github.gagankashyap2.clinic.TestDatabase;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** US-10: the runtime database user does not own the audit table and can only insert and select on it. */
class DatabaseRoleTest {

    private static final String REFUSED = "must use the restricted runtime role";

    @ParameterizedTest
    @ValueSource(strings = {
        "update audit_log set outcome = 'ALLOWED'",
        "delete from audit_log",
        "truncate audit_log",
        "alter table audit_log add column extra int",
        "alter table audit_log disable trigger all",
        "drop table audit_log",
        "alter table audit_log owner to clinic_runtime",
        "create trigger t before insert on audit_log execute function suppress_redundant_updates_trigger()",
        "grant update on audit_log to clinic_runtime with grant option; update audit_log set code = 'x'",
        "select 1 from audit_log for update",
        "create table another (id int)",
        "create temporary table audit_log (id int)",
        "create schema another",
        "delete from notes",
        "update notes set content_ciphertext = ''",
        "update prescriptions set patient_id = gen_random_uuid()",
        "update break_glass set reason_ciphertext = ''",
        "delete from break_glass",
        "delete from attachments",
        "update attachments set content_nonce = ''",
        "update attachments set patient_id = gen_random_uuid()",
        "update attachments set content_type = 'text/html'",
        "update consent set doctor_id = gen_random_uuid()",
        "update clinical_key_check set ciphertext = ''",
        "select * from flyway_schema_history"})
    void theRuntimeRoleCannot(String statement) {
        String database = TestDatabase.newDatabase();
        JdbcClient owner = TestDatabase.owner(database);
        owner.sql("insert into audit_log values (1, now(), null, null, 'REQUEST', 'DENIED', null, null, "
                + "gen_random_uuid(), null, 1, '', '')").update();

        // A refused grant is only a warning, so the statements run one at a time.
        assertThatThrownBy(() -> {
            for (String each : statement.split("; ")) {
                runtime(database).sql(each).update();
            }
        }).rootCause().hasMessageMatching("(?s).*(permission denied|must be owner).*");

        assertThat(owner.sql("select outcome from audit_log").query(String.class).list()).containsExactly("DENIED");
    }

    @Test
    void theRuntimeRoleCanInsertAndSelectEntriesAndOwnsNothing() {
        String database = TestDatabase.newDatabase();
        JdbcClient runtime = runtime(database);

        assertThat(runtime.sql("insert into audit_log values (1, now(), null, null, 'REQUEST', 'DENIED', null, "
                + "null, gen_random_uuid(), null, 1, '', '')").update()).isEqualTo(1);
        assertThat(runtime.sql("select count(*) from audit_log").query(Long.class).single()).isEqualTo(1);
        assertThat(TestDatabase.owner(database)
                .sql("select pg_get_userbyid(relowner) from pg_class where relname = 'audit_log'")
                .query(String.class)
                .single()).isEqualTo(TestDatabase.ownerUsername());
        assertThatCode(() -> start(database, TestDatabase.username(), TestDatabase.password()).close())
                .doesNotThrowAnyException();
    }

    // Startup refuses a connection that could do more.

    @Test
    void theOwnerOrASuperuserCannotRunTheApplication() {
        String database = TestDatabase.newDatabase();

        assertThatThrownBy(() -> start(database, TestDatabase.ownerUsername(), TestDatabase.ownerPassword()))
                .hasRootCauseInstanceOf(IllegalStateException.class)
                .rootCause().hasMessageContaining(REFUSED).hasMessageContaining("superuser");
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "grant update on audit_log to clinic_runtime",
        "grant delete on audit_log to clinic_runtime",
        "grant truncate on audit_log to clinic_runtime",
        "grant trigger on audit_log to clinic_runtime",
        "grant update (outcome) on audit_log to clinic_runtime",
        "grant delete on audit_log to public",
        "alter table audit_log owner to clinic_runtime",
        "grant delete on notes to clinic_runtime",
        "grant delete on attachments to clinic_runtime",
        "grant update (content_nonce) on attachments to clinic_runtime",
        "grant update (content_ciphertext) on notes to clinic_runtime",
        "grant create on schema public to clinic_runtime",
        "grant create on database {database} to clinic_runtime",
        "grant temporary on database {database} to clinic_runtime",
        "grant select on flyway_schema_history to clinic_runtime",
        "create sequence extra; grant usage on sequence extra to clinic_runtime",
        // An owner whose rights were revoked could grant them to itself again.
        "alter table audit_log owner to clinic_runtime; revoke all on audit_log from clinic_runtime; "
                + "grant select, insert on audit_log to clinic_runtime"})
    void widerRightsStopStartup(String excess) {
        String database = TestDatabase.newDatabase();
        JdbcClient owner = TestDatabase.owner(database);
        String name = owner.sql("select current_database()").query(String.class).single();
        for (String each : excess.replace("{database}", name).split("; ")) {
            owner.sql(each).update();
        }

        assertThatThrownBy(() -> start(database, TestDatabase.username(), TestDatabase.password()))
                .rootCause().hasMessageContaining(REFUSED);
    }

    @Test
    void membershipOfAnotherRoleStopsStartup() {
        String database = TestDatabase.newDatabase();
        JdbcClient owner = TestDatabase.owner(database);
        owner.sql("grant pg_write_all_data to clinic_runtime").update();
        try {
            assertThatThrownBy(() -> start(database, TestDatabase.username(), TestDatabase.password()))
                    .rootCause().hasMessageContaining("member of another role");
        } finally {
            owner.sql("revoke pg_write_all_data from clinic_runtime").update();
        }
    }

    /** An existing volume holds the first two migrations, applied by the owner, and data. */
    @Test
    void anExistingDatabaseIsUpgradedWithItsDataAndRepeatedMigrationIsHarmless() {
        String database = TestDatabase.emptyDatabase();
        Flyway.configure()
                .dataSource(database, TestDatabase.ownerUsername(), TestDatabase.ownerPassword())
                .target("2")
                .load()
                .migrate();
        JdbcClient owner = TestDatabase.owner(database);
        UUID slot = UUID.randomUUID();
        owner.sql("insert into slot values (:id, gen_random_uuid(), now(), now() + interval '1 hour', 'OPEN')")
                .param("id", slot)
                .update();

        TestDatabase.migrate(database);
        TestDatabase.migrate(database);

        assertThat(owner.sql("select id from slot").query(UUID.class).list()).containsExactly(slot);
        start(database, TestDatabase.username(), TestDatabase.password()).close();
    }

    @Test
    void theMigrateCommandSetsUpAnEmptyDatabaseAndExtraRightsAreTakenAway() {
        String database = TestDatabase.emptyDatabase();
        String[] migrate = {"migrate", "--spring.datasource.url=" + database,
            "--DB_OWNER_USERNAME=" + TestDatabase.ownerUsername(),
            "--DB_OWNER_PASSWORD=" + TestDatabase.ownerPassword(),
            "--DB_RUNTIME_PASSWORD=" + TestDatabase.password()};

        SecureClinicApplication.main(migrate);
        TestDatabase.owner(database).sql("grant all on audit_log to clinic_runtime").update();
        SecureClinicApplication.main(migrate);

        start(database, TestDatabase.username(), TestDatabase.password()).close();
    }

    /** The server could log the statement, so it must carry a verifier and never the password. */
    @Test
    void thePasswordIsSetWithoutSendingItInClearText() {
        String database = TestDatabase.emptyDatabase();
        JdbcClient owner = TestDatabase.owner(database);
        String name = owner.sql("select current_database()").query(String.class).single();
        owner.sql("alter database " + name + " set log_statement = 'all'").update();

        TestDatabase.migrate(database);

        assertThat(TestDatabase.serverLog())
                .contains("alter role clinic_runtime login password 'SCRAM-SHA-256$")
                .doesNotContain(TestDatabase.password());
        assertThat(runtime(database).sql("select current_user").query(String.class).single())
                .isEqualTo(TestDatabase.username());
    }

    private static JdbcClient runtime(String database) {
        return JdbcClient.create(
                new DriverManagerDataSource(database, TestDatabase.username(), TestDatabase.password()));
    }

    private static ConfigurableApplicationContext start(String database, String username, String password) {
        return new SpringApplicationBuilder(SecureClinicApplication.class).run(
                "--server.port=0",
                "--management.server.port=0",
                "--spring.datasource.url=" + database,
                "--spring.datasource.username=" + username,
                "--spring.datasource.password=" + password,
                "--clinic.audit.head-file=" + TestDatabase.headFile(database),
                "--clinic.crypto.active-version=1",
                "--clinic.crypto.keys-json={\"1\":\"" + TestClinicalCrypto.encodedVersionOneKey() + "\"}");
    }
}
