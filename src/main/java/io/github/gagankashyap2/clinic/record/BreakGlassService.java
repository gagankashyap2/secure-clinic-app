package io.github.gagankashyap2.clinic.record;

import io.github.gagankashyap2.clinic.audit.AuditAction;
import io.github.gagankashyap2.clinic.audit.AuditLog;
import io.github.gagankashyap2.clinic.audit.Digests;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/** Emergency reads: each needs a reason, is audited and is listed to the patient. No consent applies. */
@Service
class BreakGlassService {

    private static final int REASON_MIN = 10;
    private static final int REASON_MAX = 500;
    private static final String REASON = "reason";

    record EmergencyRead(UUID id, List<ClinicalRecordService.NoteView> notes,
            List<ClinicalRecordService.PrescriptionView> prescriptions) {

        @Override
        public String toString() {
            // Spring logs response bodies at debug level.
            return "EmergencyRead[redacted]";
        }
    }

    record Access(UUID id, UUID adminId, Instant at, String reason) {

        @Override
        public String toString() {
            return "Access[redacted]";
        }
    }

    private final ClinicalRecordService records;
    private final ClinicalRecordCrypto crypto;
    private final JdbcClient sql;
    private final AuditLog audit;

    BreakGlassService(ClinicalRecordService records, ClinicalRecordCrypto crypto, JdbcClient sql, AuditLog audit) {
        this.records = records;
        this.crypto = crypto;
        this.sql = sql;
        this.audit = audit;
    }

    /** One entry covers the pages of notes and prescriptions returned; every further page is a new read. */
    @Transactional
    EmergencyRead read(UUID adminId, UUID patientId, String reason, Pageable page) {
        requireReason(reason);
        UUID id = UUID.randomUUID();
        Instant at = Instant.now().truncatedTo(ChronoUnit.MICROS);
        var envelope = crypto.encrypt(RecordType.BREAK_GLASS, id, patientId, Map.of(REASON, reason));
        EncryptedField encrypted = envelope.fields().get(REASON);
        sql.sql("insert into break_glass (id, patient_id, admin_id, created_at, key_version, wrapped_dek_nonce, "
                        + "wrapped_dek_ciphertext, reason_nonce, reason_ciphertext) values (:id, :patient, :admin, "
                        + ":now, :version, :dekNonce, :dek, :nonce, :ciphertext)")
                .param("id", id)
                .param("patient", patientId)
                .param("admin", adminId)
                .param("now", at.atOffset(ZoneOffset.UTC))
                .param("version", envelope.keyVersion())
                .param("dekNonce", envelope.wrappedDek().nonce())
                .param("dek", envelope.wrappedDek().ciphertext())
                .param("nonce", encrypted.nonce())
                .param("ciphertext", encrypted.ciphertext())
                .update();
        EmergencyRead result = new EmergencyRead(id, records.noteViews(patientId, page),
                records.prescriptionViews(patientId, page));
        audit.allowedAt(at, AuditAction.BREAK_GLASS, patientId, id,
                Digests.of(encrypted.nonce(), encrypted.ciphertext()));
        return result;
    }

    @Transactional(readOnly = true)
    List<Access> of(UUID patientId, Pageable page) {
        return sql.sql("select id, admin_id, created_at, key_version, wrapped_dek_nonce, wrapped_dek_ciphertext, "
                        + "reason_nonce, reason_ciphertext from break_glass where patient_id = :patient "
                        + "order by created_at desc, id limit :limit offset :offset")
                .param("patient", patientId)
                .param("limit", page.getPageSize())
                .param("offset", page.getOffset())
                .query((row, number) -> {
                    UUID id = row.getObject("id", UUID.class);
                    var envelope = new ClinicalRecordCrypto.Envelope(row.getInt("key_version"),
                            new EncryptedField(row.getBytes("wrapped_dek_nonce"),
                                    row.getBytes("wrapped_dek_ciphertext")),
                            Map.of(REASON, new EncryptedField(row.getBytes("reason_nonce"),
                                    row.getBytes("reason_ciphertext"))));
                    return new Access(id, row.getObject("admin_id", UUID.class),
                            row.getObject("created_at", OffsetDateTime.class).toInstant(),
                            crypto.decrypt(RecordType.BREAK_GLASS, id, patientId, envelope).get(REASON));
                })
                .list();
    }

    /** At least ten characters besides surrounding space, and at most 500 in all. */
    private static void requireReason(String reason) {
        ClinicalRecordService.requireText(reason, REASON_MAX);
        String text = reason.strip();
        if (text.codePointCount(0, text.length()) < REASON_MIN) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid request");
        }
    }
}
