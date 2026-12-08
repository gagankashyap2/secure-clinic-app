package io.github.gagankashyap2.clinic.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.gagankashyap2.clinic.TestClinicalCrypto;
import io.github.gagankashyap2.clinic.TestDatabase;
import io.github.gagankashyap2.clinic.TestTokens;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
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
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

/** US-10: the chain head is outside the database, and verify detects edited, removed or truncated entries. */
// Pinned: log levels set by another test class otherwise carry over within the same JVM.
@SpringBootTest(properties = "logging.level.org.springframework.web=INFO")
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class AuditChainTest {

    @Autowired
    private MockMvcTester mvc;

    @Autowired
    private JdbcClient sql;

    @Autowired
    private AuditLog audit;

    @Value("${spring.datasource.url}")
    private String url;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        TestTokens.register(registry);
        TestDatabase.registerNew(registry);
        TestClinicalCrypto.register(registry);
    }

    @BeforeEach
    void threeEntries() throws IOException {
        owner().sql("truncate audit_log").update();
        Files.deleteIfExists(headFile());
        // Nulls, ids and codes: all must read back from the database exactly as hashed.
        append(null, null);
        append(UUID.randomUUID(), "CODE");
        append(UUID.randomUUID(), "");
    }

    @Test
    void anUntouchedChainIsValidAndItsHeadIsOutsideTheDatabase() throws IOException {
        assertValid(3);
        assertThat(Files.readString(headFile())).startsWith("v1 3 ");
        assertThat(mvc.get().uri("/api/admin/audit/verify")
                .header(HttpHeaders.AUTHORIZATION, bearer("DOCTOR"))).hasStatus(403);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "occurred_at = occurred_at + interval '1 microsecond'",
        "actor_id = gen_random_uuid()",
        "actor_role = 'DOCTOR'",
        "action = 'NOTE_READ'",
        "outcome = 'DENIED'",
        "patient_id = gen_random_uuid()",
        "target_id = null",
        "correlation_id = gen_random_uuid()",
        "code = null",
        "code = ''",
        "occurrences = 2",
        "hash = set_byte(hash, 0, get_byte(hash, 0) # 1)"})
    void anEditedEntryIsDetected(String change) {
        owner().sql("update audit_log set " + change + " where sequence = 2").update();

        assertProblem("ENTRY_ALTERED", 2);
    }

    @Test
    void anEntryEditedAndRehashedBreaksTheLinkToTheNext() {
        owner().sql("update audit_log set outcome = 'DENIED' where sequence = 2").update();
        rehash(2);

        assertProblem("BROKEN_LINK", 3);
    }

    @Test
    void aRemovedEntryIsDetected() {
        owner().sql("delete from audit_log where sequence = 2").update();

        assertProblem("SEQUENCE_GAP", 2);
    }

    /** Correctly linked and hashed, and after the head: only the numbering gives it away. */
    @Test
    void anEntryAddedOutOfSequenceIsDetected() {
        owner().sql("insert into audit_log select 9, occurred_at, actor_id, actor_role, action, outcome, "
                + "patient_id, target_id, correlation_id, code, occurrences, hash, hash "
                + "from audit_log where sequence = 3").update();
        rehash(9);

        assertProblem("SEQUENCE_GAP", 4);
    }

    @Test
    void truncationIsDetected() {
        owner().sql("delete from audit_log where sequence = 3").update();
        assertProblem("TRUNCATED", 3);

        owner().sql("delete from audit_log").update();
        assertProblem("TRUNCATED", 1);
    }

    /** Whoever controls the database can make the chain consistent again; the head still gives it away. */
    @Test
    void aRewrittenChainDoesNotMatchTheHead() {
        owner().sql("update audit_log set outcome = 'DENIED' where sequence = 2").update();
        rehash(2);
        relink(3);

        assertProblem("HEAD_MISMATCH", 3);
        assertThatThrownBy(() -> append(null, null)).isInstanceOf(AuditUnavailableException.class);
    }

    @Test
    void aMissingOrUnreadableHeadIsReported() throws IOException {
        Files.delete(headFile());
        assertThat(verify()).bodyJson().isLenientlyEqualTo("{\"valid\":false,\"problem\":\"HEAD_MISSING\"}");

        Files.writeString(headFile(), "v1 3 not-a-hash\n");
        assertThat(verify()).bodyJson().isLenientlyEqualTo("{\"valid\":false,\"problem\":\"HEAD_UNREADABLE\"}");
    }

    @Test
    void aLogAheadOfItsHeadIsNormalAndTheHeadNeverMovesBack() throws IOException {
        AuditHead head = new AuditHead(headFile());
        AuditHead.Link third = head.read().orElseThrow();
        byte[] second = sql.sql("select hash from audit_log where sequence = 2")
                .query((row, number) -> row.getBytes(1))
                .single();

        head.advance(new AuditHead.Link(2, second));
        assertThat(head.read().orElseThrow().sequence()).isEqualTo(3);

        Files.delete(headFile());
        head.advance(new AuditHead.Link(2, second));
        assertValid(3);
        append(null, null);
        assertValid(4);
        assertThat(head.read().orElseThrow().sequence()).isEqualTo(4).isGreaterThan(third.sequence());
    }

    /** The head exists before the first entry commits, so a stop right after that commit is no alarm. */
    @Test
    void aStopBeforeTheFirstHeadWriteIsNotAMissingHead() throws IOException {
        owner().sql("truncate audit_log").update();
        Files.delete(headFile());
        // Head writes after the first one fail: exactly what a stop after the commit leaves behind.
        Path temporary = headFile().resolveSibling("head.tmp");
        owner().sql("create function block_head() returns trigger language plpgsql as "
                + "'begin perform pg_sleep(1); return new; end'").update();
        owner().sql("create trigger block_head after insert on audit_log for each row execute function "
                + "block_head()").update();
        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
            Future<?> first = executor.submit(() -> append(null, null));
            // The genesis head is written before the insert; then the way to the next write is blocked.
            while (!Files.exists(headFile()) && !first.isDone()) {
                Thread.onSpinWait();
            }
            Files.createDirectory(temporary);
            assertThatThrownBy(first::get).hasCauseInstanceOf(AuditUnavailableException.class);
        } finally {
            owner().sql("drop function block_head() cascade").update();
            Files.deleteIfExists(temporary);
        }

        assertValid(1);
        append(null, null);
        assertValid(2);
    }

    @Test
    void entriesAppendedAtOnceFormOneChain() throws Exception {
        try (ExecutorService executor = Executors.newFixedThreadPool(8)) {
            List<Future<?>> appends = new ArrayList<>();
            for (int i = 0; i < 80; i++) {
                appends.add(executor.submit(() -> append(UUID.randomUUID(), "CODE")));
            }
            for (Future<?> append : appends) {
                append.get();
            }
        }

        assertValid(83);
        assertThat(Files.readString(headFile())).startsWith("v1 83 ");
    }

    // Re-anchoring, as the operator command does it: with the runtime role.

    @Test
    void reanchoringAcceptsAConsistentLogWhoseHeadIsGone() throws IOException {
        Files.delete(headFile());
        assertThatThrownBy(() -> append(null, null)).isInstanceOf(AuditUnavailableException.class);

        assertThat(reanchor()).isEqualTo(3);

        assertValid(4);
        assertThat(sql.sql("select action from audit_log where sequence = 4").query(String.class).single())
                .isEqualTo("AUDIT_REANCHOR");
        append(null, null);
        assertValid(5);
    }

    @Test
    void reanchoringNeverReplacesAHead() throws IOException {
        owner().sql("delete from audit_log where sequence = 3").update();
        String head = Files.readString(headFile());

        assertThatThrownBy(this::reanchor).hasMessageContaining("move it aside");

        assertThat(Files.readString(headFile())).isEqualTo(head);
        assertProblem("TRUNCATED", 3);
    }

    @Test
    void reanchoringRefusesAnInconsistentLog() throws IOException {
        Files.delete(headFile());
        owner().sql("update audit_log set outcome = 'DENIED' where sequence = 2").update();

        assertThatThrownBy(this::reanchor).hasMessageContaining("ENTRY_ALTERED at sequence 2");

        assertThat(headFile()).doesNotExist();
    }

    private long reanchor() {
        return ReanchorCommand.reanchor(
                new DriverManagerDataSource(url, TestDatabase.username(), TestDatabase.password()), headFile());
    }

    private void append(UUID target, String code) {
        audit.record(AuditAction.USER_ROLE, AuditOutcome.INTENT, target, code);
    }

    /** What someone with the database can do: recompute an entry's hash after changing it. */
    private void rehash(long sequence) {
        JdbcClient owner = owner();
        AuditEntry entry = owner.sql("select * from audit_log where sequence = :sequence")
                .param("sequence", sequence)
                .query((row, number) -> AuditEntry.read(row))
                .single();
        owner.sql("update audit_log set hash = :hash where sequence = :sequence")
                .param("hash", entry.hash())
                .param("sequence", sequence)
                .update();
    }

    private void relink(long sequence) {
        owner().sql("update audit_log set previous_hash = (select hash from audit_log where sequence = :previous) "
                        + "where sequence = :sequence")
                .param("previous", sequence - 1)
                .param("sequence", sequence)
                .update();
        rehash(sequence);
    }

    private JdbcClient owner() {
        return TestDatabase.owner(url);
    }

    private Path headFile() {
        return TestDatabase.headFile(url);
    }

    private MvcTestResult verify() {
        return mvc.get().uri("/api/admin/audit/verify").header(HttpHeaders.AUTHORIZATION, bearer("ADMIN")).exchange();
    }

    private void assertValid(long entries) {
        assertThat(verify()).hasStatusOk().bodyJson()
                .isLenientlyEqualTo("{\"valid\":true,\"entries\":" + entries + ",\"problem\":null}");
    }

    private void assertProblem(String problem, long sequence) {
        assertThat(verify()).hasStatusOk().bodyJson().isLenientlyEqualTo(
                "{\"valid\":false,\"problem\":\"" + problem + "\",\"sequence\":" + sequence + "}");
    }

    private static String bearer(String role) {
        return "Bearer " + TestTokens.sign(TestTokens.claims(UUID.randomUUID(), role).build());
    }
}
