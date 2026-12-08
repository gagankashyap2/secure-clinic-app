package io.github.gagankashyap2.clinic.audit;

import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Rechecks the whole chain, from the first entry, and compares it with the head file. */
final class AuditVerifier {

    private static final int BATCH = 500;

    enum Problem {
        HEAD_MISSING,
        HEAD_UNREADABLE,
        SEQUENCE_GAP,
        BROKEN_LINK,
        ENTRY_ALTERED,
        HEAD_MISMATCH,
        TRUNCATED,
        REASON_ALTERED
    }

    /** {@code sequence} is where the first problem was found; {@code entries} counts those that passed. */
    record Result(boolean valid, long entries, Problem problem, Long sequence) {
    }

    private record Row(AuditEntry entry, byte[] hash, byte[] reasonNonce, byte[] reasonCiphertext) {
    }

    private final JdbcClient sql;

    AuditVerifier(JdbcClient sql) {
        this.sql = sql;
    }

    Result verify(AuditHead head) {
        Optional<AuditHead.Link> anchored;
        try {
            // Read before the log: whatever the head names was committed before it was written.
            anchored = head.read();
        } catch (RuntimeException unreadable) {
            return new Result(false, 0, Problem.HEAD_UNREADABLE, null);
        }
        Result chain = checkChain(anchored.orElse(null));
        if (!chain.valid()) {
            return chain;
        }
        if (anchored.isEmpty() && chain.entries() > 0) {
            return new Result(false, chain.entries(), Problem.HEAD_MISSING, null);
        }
        if (anchored.isPresent() && anchored.get().sequence() > chain.entries()) {
            return new Result(false, chain.entries(), Problem.TRUNCATED, chain.entries() + 1);
        }
        return chain;
    }

    /** Internal consistency, and the anchored entry's hash if an anchor is given. */
    Result checkChain(AuditHead.Link anchored) {
        AuditHead.Link previous = AuditHead.Link.START;
        List<Row> rows;
        do {
            rows = rowsAfter(previous.sequence());
            for (Row row : rows) {
                AuditEntry entry = row.entry();
                long expected = previous.sequence() + 1;
                Problem problem = null;
                if (entry.sequence() != expected) {
                    problem = Problem.SEQUENCE_GAP;
                } else if (!MessageDigest.isEqual(entry.previousHash(), previous.hash())) {
                    problem = Problem.BROKEN_LINK;
                } else if (!MessageDigest.isEqual(entry.hash(), row.hash())) {
                    problem = Problem.ENTRY_ALTERED;
                } else if (anchored != null && anchored.sequence() == expected
                        && !MessageDigest.isEqual(anchored.hash(), row.hash())) {
                    problem = Problem.HEAD_MISMATCH;
                } else if (!reasonMatches(row)) {
                    problem = Problem.REASON_ALTERED;
                }
                if (problem != null) {
                    return new Result(false, previous.sequence(), problem, expected);
                }
                previous = new AuditHead.Link(expected, row.hash());
            }
        } while (rows.size() == BATCH);
        return new Result(true, previous.sequence(), null, null);
    }

    /** An emergency read's reason lives outside the chain; its entry holds the ciphertext's digest. */
    private static boolean reasonMatches(Row row) {
        if (!AuditAction.BREAK_GLASS.name().equals(row.entry().action())
                || !AuditOutcome.ALLOWED.name().equals(row.entry().outcome())) {
            return true;
        }
        return row.reasonCiphertext() != null && digest(row.reasonNonce(), row.reasonCiphertext())
                .equals(row.entry().code());
    }

    static String digest(byte[] nonce, byte[] ciphertext) {
        return HexFormat.of().formatHex(AuditEntry.sha256(nonce, ciphertext));
    }

    private List<Row> rowsAfter(long sequence) {
        return sql.sql("select a.*, b.reason_nonce, b.reason_ciphertext from audit_log a "
                        + "left join break_glass b on a.action = 'BREAK_GLASS' and b.id = a.target_id "
                        + "and b.patient_id = a.patient_id "
                        + "where a.sequence > :after order by a.sequence limit :limit")
                .param("after", sequence)
                .param("limit", BATCH)
                .query((row, number) -> new Row(AuditEntry.read(row), row.getBytes("hash"),
                        row.getBytes("reason_nonce"), row.getBytes("reason_ciphertext")))
                .list();
    }
}
