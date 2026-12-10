package io.github.gagankashyap2.clinic.audit;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * The log as CSV, so the chain can be rechecked offline. Ids, constant codes and hashes only: the log
 * holds nothing else. An export that is too large is refused, never cut short, and it is itself logged
 * before any of it is sent.
 */
@RestController
class AuditExportController {

    static final Duration MAX_RANGE = Duration.ofDays(31);
    static final int MAX_ROWS = 5_000;
    private static final Instant EARLIEST = Instant.parse("2000-01-01T00:00:00Z");
    private static final Instant LATEST = Instant.parse("2200-01-01T00:00:00Z");

    private static final String HEADER = "sequence,time,actor_id,role,action,outcome,patient_id,target_id,"
            + "correlation_id,code,occurrences,previous_hash,hash";

    private final JdbcClient sql;
    private final AuditLog audit;

    AuditExportController(JdbcClient sql, AuditLog audit) {
        this.sql = sql;
        this.audit = audit;
    }

    /** From is included, to is not. */
    @GetMapping("/api/admin/audit/export")
    ResponseEntity<byte[]> export(@RequestParam Instant from, @RequestParam Instant to) {
        if (from.isBefore(EARLIEST) || to.isAfter(LATEST) || !from.isBefore(to)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid request");
        }
        if (Duration.between(from, to).compareTo(MAX_RANGE) > 0) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "Range is longer than 31 days");
        }
        List<String> rows = sql.sql("select " + AuditEntry.COLUMNS + " from audit_log "
                        + "where occurred_at >= :from and occurred_at < :to order by sequence limit :limit")
                .param("from", from.atOffset(ZoneOffset.UTC))
                .param("to", to.atOffset(ZoneOffset.UTC))
                .param("limit", MAX_ROWS + 1)
                .query((row, number) -> line(row))
                .list();
        if (rows.size() > MAX_ROWS) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "More than 5000 entries in range");
        }
        try {
            // Before any data leaves: an export that cannot be logged is not given.
            audit.record(AuditAction.AUDIT_EXPORT, AuditOutcome.ALLOWED, null, null);
        } catch (RuntimeException unlogged) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        }
        StringBuilder csv = new StringBuilder(HEADER).append("\r\n");
        rows.forEach(row -> csv.append(row).append("\r\n"));
        return ResponseEntity.ok()
                .contentType(new MediaType("text", "csv", StandardCharsets.UTF_8))
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment().filename("audit-export.csv").build().toString())
                .header("X-Content-Type-Options", "nosniff")
                .cacheControl(CacheControl.noStore())
                .body(csv.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static String line(java.sql.ResultSet row) throws java.sql.SQLException {
        HexFormat hex = HexFormat.of();
        Object[] cells = {row.getLong("sequence"),
                row.getObject("occurred_at", OffsetDateTime.class).toInstant(),
                row.getObject("actor_id", UUID.class), row.getString("actor_role"), row.getString("action"),
                row.getString("outcome"), row.getObject("patient_id", UUID.class),
                row.getObject("target_id", UUID.class), row.getObject("correlation_id", UUID.class),
                row.getString("code"), row.getLong("occurrences"), hex.formatHex(row.getBytes("previous_hash")),
                hex.formatHex(row.getBytes("hash"))};
        return Arrays.stream(cells).map(CsvCell::of).collect(Collectors.joining(","));
    }
}
