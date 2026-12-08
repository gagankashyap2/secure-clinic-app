package io.github.gagankashyap2.clinic.audit;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.UUID;

/** One row of the audit log. It holds ids and constant codes only: no clinical text, paths or free text. */
record AuditEntry(long sequence, Instant occurredAt, UUID actorId, String actorRole, String action, String outcome,
        UUID patientId, UUID targetId, UUID correlationId, String code, long occurrences, byte[] previousHash) {

    static final String COLUMNS = "sequence, occurred_at, actor_id, actor_role, action, outcome, patient_id, "
            + "target_id, correlation_id, code, occurrences, previous_hash, hash";

    static AuditEntry read(ResultSet row) throws SQLException {
        return new AuditEntry(row.getLong("sequence"),
                row.getObject("occurred_at", OffsetDateTime.class).toInstant(),
                row.getObject("actor_id", UUID.class), row.getString("actor_role"), row.getString("action"),
                row.getString("outcome"), row.getObject("patient_id", UUID.class),
                row.getObject("target_id", UUID.class), row.getObject("correlation_id", UUID.class),
                row.getString("code"), row.getLong("occurrences"), row.getBytes("previous_hash"));
    }

    /**
     * SHA-256 over every field in a fixed order, each preceded by its length; a null has length -1, so it
     * differs from an empty text. Times are whole microseconds, which is what the database keeps. The
     * first part versions this encoding.
     */
    byte[] hash() {
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            for (Object field : new Object[] {"clinic-audit:v1", sequence,
                    occurredAt.getEpochSecond() * 1_000_000 + occurredAt.getNano() / 1_000, actorId, actorRole,
                    action, outcome, patientId, targetId, correlationId, code, occurrences,
                    HexFormat.of().formatHex(previousHash)}) {
                if (field == null) {
                    out.writeInt(-1);
                } else {
                    byte[] value = field.toString().getBytes(StandardCharsets.UTF_8);
                    out.writeInt(value.length);
                    out.write(value);
                }
            }
        } catch (IOException impossible) {
            throw new UncheckedIOException(impossible);
        }
        return sha256(bytes.toByteArray());
    }

    static byte[] sha256(byte[]... parts) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (byte[] part : parts) {
                digest.update(part);
            }
            return digest.digest();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
