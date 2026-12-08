package io.github.gagankashyap2.clinic.record;

import io.github.gagankashyap2.clinic.audit.AuditAction;
import io.github.gagankashyap2.clinic.audit.AuditLog;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Re-wraps the DEKs of older records with the active key. Each batch commits on its own, so a run that
 * stops keeps its progress and can be repeated. A row that cannot be unwrapped is counted and passed
 * over: batches continue after the last id seen, not from the start.
 */
@Service
class ClinicalRecordRotationService {

    static final int BATCH_SIZE = 100;

    record Result(int rotated, int failed) {
    }

    private record Row(UUID id, UUID patientId, int keyVersion, EncryptedField wrappedDek) {
    }

    private record Batch(int rotated, int failed, int size, UUID lastId) {
    }

    private final JdbcClient sql;
    private final TransactionTemplate transaction;
    private final ClinicalRecordCrypto crypto;

    private final AuditLog audit;

    ClinicalRecordRotationService(JdbcClient sql, TransactionTemplate transaction, ClinicalRecordCrypto crypto,
            AuditLog audit) {
        this.audit = audit;
        this.sql = sql;
        this.transaction = transaction;
        this.crypto = crypto;
    }

    Result rotate() {
        int rotated = 0;
        int failed = 0;
        // Nothing is re-wrapped unless the run can be recorded.
        transaction.executeWithoutResult(
                status -> audit.allowed(AuditAction.KEY_ROTATION, null, null, "STARTED", 1));
        for (RecordType type : RecordType.values()) {
            UUID after = new UUID(0, 0);
            Batch batch;
            do {
                UUID from = after;
                batch = transaction.execute(status -> rotateBatch(type, from));
                rotated += batch.rotated();
                failed += batch.failed();
                after = batch.lastId();
            } while (batch.size() == BATCH_SIZE);
        }
        return new Result(rotated, failed);
    }

    private Batch rotateBatch(RecordType type, UUID after) {
        List<Row> rows = sql.sql("select id, patient_id, key_version, wrapped_dek_nonce, wrapped_dek_ciphertext "
                        + "from " + type.table() + " where key_version < :active and id > :after "
                        + "order by id limit :limit for update")
                .param("active", crypto.activeVersion())
                .param("after", after)
                .param("limit", BATCH_SIZE)
                .query((row, number) -> new Row(row.getObject("id", UUID.class),
                        row.getObject("patient_id", UUID.class), row.getInt("key_version"),
                        new EncryptedField(row.getBytes("wrapped_dek_nonce"),
                                row.getBytes("wrapped_dek_ciphertext"))))
                .list();
        int rotated = 0;
        int failed = 0;
        for (Row row : rows) {
            EncryptedField wrapped;
            try {
                wrapped = crypto.rewrap(type, row.id(), row.patientId(), row.keyVersion(), row.wrappedDek());
            } catch (ClinicalRecordCryptoException unreadable) {
                failed++;
                continue;
            }
            sql.sql("update " + type.table() + " set key_version = :version, wrapped_dek_nonce = :nonce, "
                            + "wrapped_dek_ciphertext = :ciphertext where id = :id")
                    .param("version", crypto.activeVersion())
                    .param("nonce", wrapped.nonce())
                    .param("ciphertext", wrapped.ciphertext())
                    .param("id", row.id())
                    .update();
            rotated++;
        }
        if (rotated > 0) {
            // With the batch, so that the log counts exactly the rows that changed.
            audit.allowed(AuditAction.KEY_ROTATION, null, null, type.name(), rotated);
        }
        UUID lastId = rows.isEmpty() ? after : rows.getLast().id();
        return new Batch(rotated, failed, rows.size(), lastId);
    }
}
