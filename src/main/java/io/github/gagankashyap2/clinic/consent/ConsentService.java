package io.github.gagankashyap2.clinic.consent;

import io.github.gagankashyap2.clinic.audit.AuditAction;
import io.github.gagankashyap2.clinic.audit.AuditLog;
import io.github.gagankashyap2.clinic.audit.AuditedRefusal;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * A grant lets one doctor read all of a patient's records until the patient revokes it. It is read from
 * the database on every request, so revocation applies to the next one.
 */
@Service
public class ConsentService {

    record Consent(UUID doctorId, Instant grantedAt) {

        @Override
        public String toString() {
            // Spring logs response bodies at debug level.
            return "Consent[redacted]";
        }
    }

    private final JdbcClient sql;
    private final AuditLog audit;

    ConsentService(JdbcClient sql, AuditLog audit) {
        this.sql = sql;
        this.audit = audit;
    }

    /**
     * Refuses a doctor without a grant. A grant found is share-locked, so a revocation waits until the
     * caller's transaction has ended.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void require(UUID patientId, UUID doctorId, AuditAction action, UUID recordId) {
        boolean granted = !sql.sql("select 1 from consent where patient_id = :patient and doctor_id = :doctor "
                        + "for share")
                .param("patient", patientId)
                .param("doctor", doctorId)
                .query(Integer.class)
                .list()
                .isEmpty();
        if (!granted) {
            throw new AuditedRefusal(HttpStatus.FORBIDDEN, "No consent", action, patientId, recordId, "NO_CONSENT");
        }
    }

    @Transactional
    void grant(UUID patientId, UUID doctorId) {
        sql.sql("insert into consent (patient_id, doctor_id, granted_at) values (:patient, :doctor, :now) "
                        + "on conflict (patient_id, doctor_id) do nothing")
                .param("patient", patientId)
                .param("doctor", doctorId)
                .param("now", OffsetDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS))
                .update();
        audit.allowed(AuditAction.CONSENT_GRANT, patientId, doctorId);
    }

    @Transactional
    void revoke(UUID patientId, UUID doctorId) {
        sql.sql("delete from consent where patient_id = :patient and doctor_id = :doctor")
                .param("patient", patientId)
                .param("doctor", doctorId)
                .update();
        audit.allowed(AuditAction.CONSENT_REVOKE, patientId, doctorId);
    }

    List<Consent> of(UUID patientId, Pageable page) {
        return sql.sql("select doctor_id, granted_at from consent where patient_id = :patient "
                        + "order by granted_at desc, doctor_id limit :limit offset :offset")
                .param("patient", patientId)
                .param("limit", page.getPageSize())
                .param("offset", page.getOffset())
                .query((row, number) -> new Consent(row.getObject("doctor_id", UUID.class),
                        row.getObject("granted_at", OffsetDateTime.class).toInstant()))
                .list();
    }
}
