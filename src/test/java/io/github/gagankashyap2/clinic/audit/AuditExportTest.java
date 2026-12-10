package io.github.gagankashyap2.clinic.audit;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.gagankashyap2.clinic.TestClinicalCrypto;
import io.github.gagankashyap2.clinic.TestDatabase;
import io.github.gagankashyap2.clinic.TestTokens;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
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

/** US-16: the administrator's CSV export of the audit log: bounded, escaped, free of text, and itself logged. */
@SpringBootTest(properties = "logging.level.org.springframework.web=INFO")
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class AuditExportTest {

    private static final String HEADER = "sequence,time,actor_id,role,action,outcome,patient_id,target_id,"
            + "correlation_id,code,occurrences,previous_hash,hash";
    private static final Instant BASE = Instant.parse("2030-01-01T00:00:00Z");

    @Autowired
    private MockMvcTester mvc;

    @Autowired
    private AuditLog audit;

    @Autowired
    private DenialRecorder denials;

    @Value("${spring.datasource.url}")
    private String url;

    private final UUID admin = UUID.randomUUID();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        TestTokens.register(registry);
        TestDatabase.registerNew(registry);
        TestClinicalCrypto.register(registry);
    }

    @BeforeEach
    void emptyLog() throws IOException {
        denials.flushAtShutdown();
        owner().sql("truncate audit_log").update();
        Files.deleteIfExists(headFile());
    }

    @AfterEach
    void repair() throws IOException {
        owner().sql("alter table audit_log drop constraint if exists refuse_all").update();
        Files.deleteIfExists(headFile().resolveSibling("head.tmp"));
    }

    @Test
    void anExportListsTheChainWithTheColumnsAndIsHeadedAsAFileDownload() {
        UUID target = UUID.randomUUID();
        audit.record(AuditAction.USER_ROLE, AuditOutcome.INTENT, target, "DOCTOR");
        audit.record(AuditAction.USER_ROLE, AuditOutcome.SUCCEEDED, target, null);
        audit.record(AuditAction.USER_ENABLE, AuditOutcome.FAILED, null, "x");

        MvcTestResult result = export(admin, "ADMIN", recent());

        assertThat(result).hasStatusOk();
        var response = result.getResponse();
        assertThat(response.getContentType()).isEqualTo("text/csv;charset=UTF-8");
        assertThat(response.getHeader(HttpHeaders.CONTENT_DISPOSITION)).startsWith("attachment");
        assertThat(response.getHeader("X-Content-Type-Options")).isEqualTo("nosniff");
        assertThat(response.getHeader(HttpHeaders.CACHE_CONTROL)).contains("no-store");
        List<List<String>> records = records(result);
        assertThat(String.join(",", records.get(0))).isEqualTo(HEADER);
        assertThat(records).hasSize(4).allSatisfy(record -> assertThat(record).hasSize(13));
        assertThat(records.get(1)).startsWith("1").contains("USER_ROLE", "INTENT", target.toString(), "DOCTOR");
        // Rechecking offline: every entry names the hash of the one before, and the last is the log's.
        for (int row = 2; row < records.size(); row++) {
            assertThat(records.get(row).get(11)).isEqualTo(records.get(row - 1).get(12));
        }
        assertThat(records.get(1).get(11)).isEqualTo("0".repeat(64));
        assertThat(records.get(3).get(12)).isEqualTo(HexFormat.of().formatHex(
                owner().sql("select hash from audit_log where sequence = 3").query(byte[].class).single()));
    }

    @Test
    void aCellThatCouldRunAsAFormulaIsMadePlainText() {
        audit.record(AuditAction.USER_ROLE, AuditOutcome.INTENT, null, "=cmd|' /C calc'!A0");
        audit.record(AuditAction.USER_ROLE, AuditOutcome.INTENT, null, "@SUM(1)");
        audit.record(AuditAction.USER_ROLE, AuditOutcome.INTENT, null, "-1+1");

        List<List<String>> records = records(export(admin, "ADMIN", recent()));

        assertThat(records.subList(1, 4)).extracting(record -> record.get(9))
                .containsExactly("'=cmd|' /C calc'!A0", "'@SUM(1)", "'-1+1");
    }

    @ParameterizedTest
    @ValueSource(strings = {"=1+1", "+1", "-1", "@A1", "\tx", "\rx"})
    void everyFormulaStartIsPrefixed(String cell) {
        assertThat(CsvCell.of(cell)).isEqualTo(cell.startsWith("\r") ? "\"'\rx\"" : "'" + cell);
    }

    @Test
    void textIsQuotedWhenItNeedsToBe() {
        assertThat(CsvCell.of("plain")).isEqualTo("plain");
        assertThat(CsvCell.of(null)).isEmpty();
        assertThat(CsvCell.of("a,b")).isEqualTo("\"a,b\"");
        assertThat(CsvCell.of("say \"x\"")).isEqualTo("\"say \"\"x\"\"\"");
        assertThat(CsvCell.of("ADMIN,DOCTOR")).isEqualTo("\"ADMIN,DOCTOR\"");
        assertThat(CsvCell.of("line\nbreak")).isEqualTo("\"line\nbreak\"");
    }

    @Test
    void refusedRequestsAreExportedWithoutTheirPathOrText() {
        String marker = "SECRETMARKER" + UUID.randomUUID().toString().substring(0, 8);
        UUID someone = UUID.randomUUID();
        for (String path : List.of("/api/notes", "/api/notes/" + UUID.randomUUID(), "/api/doctor/patients/"
                + UUID.randomUUID() + "/notes?q=" + marker, "/api/admin/users/" + marker)) {
            mvc.get().uri(path).header(HttpHeaders.AUTHORIZATION, bearer(someone, "ADMIN")).exchange();
        }
        mvc.get().uri("/api/notes?reason=" + marker).header(HttpHeaders.AUTHORIZATION, bearer(someone, "ADMIN"))
                .exchange();
        denials.flushAtShutdown();

        MvcTestResult result = export(admin, "ADMIN", recent());

        assertThat(result).hasStatusOk();
        List<List<String>> records = records(result);
        assertThat(records.size()).isGreaterThan(1);
        assertThat(String.join(",", records.get(0))).isEqualTo(HEADER);
        assertThat(records).allSatisfy(record -> assertThat(record).hasSize(13));
        String body = body(result);
        assertThat(body).doesNotContain(marker).doesNotContain("/api").doesNotContain("?");
        assertThat(records.subList(1, records.size())).extracting(record -> record.get(5)).containsOnly("DENIED");
    }

    @Test
    void onlyAnAdministratorMayExportAndARefusalIsRecorded() {
        for (String role : List.of("PATIENT", "DOCTOR")) {
            UUID caller = UUID.randomUUID();
            MvcTestResult result = export(caller, role, recent());

            assertThat(result).hasStatus(403);
            assertThat(body(result)).doesNotContain(HEADER);
            denials.flushAtShutdown();
            assertThat(owner().sql("select actor_id::text || ' ' || actor_role || ' ' || action || ' ' || outcome "
                            + "|| ' ' || code from audit_log where actor_id = :id")
                    .param("id", caller).query(String.class).list())
                    .containsExactly(caller + " " + role + " AUDIT_EXPORT DENIED ROLE");
        }
        assertThat(mvc.get().uri("/api/admin/audit/export?" + recent())).hasStatus(401);
    }

    @Test
    void aRangeOfMoreThan31DaysOrMoreThan5000EntriesIsRefusedNeverCutShort() throws IOException {
        Instant from = BASE;
        assertThat(exportRange(from, from.plus(Duration.ofDays(31)).plusSeconds(1))).hasStatus(422);
        assertThat(exportRange(from, from.plus(Duration.ofDays(31)))).hasStatusOk();

        seed(5001);
        MvcTestResult full = exportRange(BASE, BASE.plusSeconds(5001));
        assertThat(full).hasStatusOk();
        assertThat(records(full)).hasSize(5001);
        long logged = count();
        MvcTestResult over = exportRange(BASE, BASE.plusSeconds(5002));
        assertThat(over).hasStatus(422);
        assertThat(body(over)).doesNotContain(HEADER);
        assertThat(count()).isEqualTo(logged);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "from=2030-01-01T00:00:00Z", "to=2030-01-02T00:00:00Z",
        "from=yesterday&to=2030-01-02T00:00:00Z", "from=2030-01-02T00:00:00Z&to=2030-01-01T00:00:00Z",
        "from=2030-01-01T00:00:00Z&to=2030-01-01T00:00:00Z",
        "from=-999999999-01-01T00:00:00Z&to=2030-01-01T00:00:00Z",
        "from=2030-01-01T00:00:00Z&to=+999999999-12-31T00:00:00Z"})
    void bothEndsOfTheRangeAreRequiredAndInOrder(String query) {
        assertThat(mvc.get().uri("/api/admin/audit/export?" + query)
                .header(HttpHeaders.AUTHORIZATION, bearer(admin, "ADMIN"))).hasStatus(400);
    }

    @Test
    void everyExportIsAnEntryOfItsOwnAndTheChainStaysValid() {
        audit.record(AuditAction.USER_ROLE, AuditOutcome.INTENT, null, "A");

        assertThat(export(admin, "ADMIN", recent())).hasStatusOk();
        assertThat(export(admin, "ADMIN", recent())).hasStatusOk();

        assertThat(owner().sql("select actor_id::text || ' ' || actor_role || ' ' || outcome from audit_log "
                        + "where action = 'AUDIT_EXPORT' order by sequence").query(String.class).list())
                .containsExactly(admin + " ADMIN ALLOWED", admin + " ADMIN ALLOWED");
        // The second export lists the first.
        assertThat(records(export(admin, "ADMIN", recent())).stream().map(record -> record.get(4)))
                .contains("AUDIT_EXPORT");
        assertThat(mvc.get().uri("/api/admin/audit/verify").header(HttpHeaders.AUTHORIZATION, bearer(admin, "ADMIN")))
                .hasStatusOk().bodyJson().isLenientlyEqualTo("{\"valid\":true}");
    }

    @Test
    void whenTheExportCannotBeLoggedNothingIsSent() {
        audit.record(AuditAction.USER_ROLE, AuditOutcome.INTENT, null, "A");
        owner().sql("alter table audit_log add constraint refuse_all check (false) not valid").update();

        MvcTestResult result = export(admin, "ADMIN", recent());

        assertThat(result).hasStatus(503);
        assertThat(result.getResponse().getContentAsByteArray()).isEmpty();
        assertThat(result.getResponse().getContentType()).isNull();
        assertThat(count()).isEqualTo(1);
    }

    @Test
    void whenTheHeadCannotBeAdvancedNothingIsSent() throws IOException {
        audit.record(AuditAction.USER_ROLE, AuditOutcome.INTENT, null, "A");
        Files.createDirectory(headFile().resolveSibling("head.tmp"));

        MvcTestResult result = export(admin, "ADMIN", recent());

        assertThat(result).hasStatus(503);
        assertThat(result.getResponse().getContentAsByteArray()).isEmpty();
    }

    private MvcTestResult export(UUID subject, String role, String query) {
        return mvc.get().uri("/api/admin/audit/export?" + query)
                .header(HttpHeaders.AUTHORIZATION, bearer(subject, role)).exchange();
    }

    private MvcTestResult exportRange(Instant from, Instant to) {
        return export(admin, "ADMIN", "from=" + from + "&to=" + to);
    }

    private static String recent() {
        Instant now = Instant.now();
        return "from=" + now.minus(Duration.ofHours(1)) + "&to=" + now.plus(Duration.ofHours(1));
    }

    /** A real chain of n entries, one second apart from BASE + 1 second, with the head at its end. */
    private void seed(int n) throws IOException {
        owner().sql("truncate audit_log").update();
        byte[] previous = new byte[32];
        UUID correlation = UUID.randomUUID();
        for (int i = 1; i <= n; i++) {
            AuditEntry entry = new AuditEntry(i, BASE.plusSeconds(i).truncatedTo(ChronoUnit.MICROS), null, null,
                    "USER_ROLE", "INTENT", null, null, correlation, null, 1, previous);
            byte[] hash = entry.hash();
            owner().sql("insert into audit_log (" + AuditEntry.COLUMNS + ") values (:sequence, :at, null, null, "
                            + ":action, :outcome, null, null, :correlation, null, 1, :previous, :hash)")
                    .param("sequence", entry.sequence())
                    .param("at", entry.occurredAt().atOffset(java.time.ZoneOffset.UTC))
                    .param("action", entry.action())
                    .param("outcome", entry.outcome())
                    .param("correlation", correlation)
                    .param("previous", previous)
                    .param("hash", hash)
                    .update();
            previous = hash;
        }
        new AuditHead(headFile()).advance(new AuditHead.Link(n, previous));
    }

    private long count() {
        return owner().sql("select count(*) from audit_log").query(Long.class).single();
    }

    private static String body(MvcTestResult result) {
        return new String(result.getResponse().getContentAsByteArray(), java.nio.charset.StandardCharsets.UTF_8);
    }

    /** Records of the CSV body, by the rules of RFC 4180. */
    private static List<List<String>> records(MvcTestResult result) {
        String body = body(result);
        List<List<String>> records = new ArrayList<>();
        List<String> record = new ArrayList<>();
        StringBuilder cell = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < body.length(); i++) {
            char c = body.charAt(i);
            if (quoted) {
                if (c == '"' && i + 1 < body.length() && body.charAt(i + 1) == '"') {
                    cell.append('"');
                    i++;
                } else if (c == '"') {
                    quoted = false;
                } else {
                    cell.append(c);
                }
            } else if (c == '"') {
                quoted = true;
            } else if (c == ',') {
                record.add(cell.toString());
                cell.setLength(0);
            } else if (c == '\r' && i + 1 < body.length() && body.charAt(i + 1) == '\n') {
                record.add(cell.toString());
                cell.setLength(0);
                records.add(record);
                record = new ArrayList<>();
                i++;
            } else {
                cell.append(c);
            }
        }
        assertThat(cell).isEmpty();
        assertThat(record).isEmpty();
        return records;
    }

    private static String bearer(UUID subject, String role) {
        return "Bearer " + TestTokens.sign(TestTokens.claims(subject, role).build());
    }

    private JdbcClient owner() {
        return TestDatabase.owner(url);
    }

    private Path headFile() {
        return TestDatabase.headFile(url);
    }
}
