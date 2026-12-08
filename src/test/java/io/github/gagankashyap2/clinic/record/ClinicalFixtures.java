package io.github.gagankashyap2.clinic.record;

import io.github.gagankashyap2.clinic.TestTokens;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Synthetic appointments, tokens and request bodies for the clinical record tests. */
final class ClinicalFixtures {

    private static final AtomicInteger SLOTS = new AtomicInteger();

    private ClinicalFixtures() {
    }

    /** A booking whose short slot has just ended, so that an accepted one can be written about. */
    static UUID appointment(JdbcClient sql, UUID doctor, UUID patient, String status) {
        Instant start = Instant.now().minus(Duration.ofMinutes(1 + SLOTS.incrementAndGet()));
        return appointment(sql, doctor, patient, status, start, start.plusSeconds(30));
    }

    static UUID appointment(JdbcClient sql, UUID doctor, UUID patient, String status, Instant start, Instant end) {
        UUID slotId = UUID.randomUUID();
        UUID appointmentId = UUID.randomUUID();
        sql.sql("insert into slot (id, doctor_id, starts_at, ends_at, status) "
                        + "values (:id, :doctor, :start, :end, 'OPEN')")
                .param("id", slotId)
                .param("doctor", doctor)
                .param("start", Timestamp.from(start))
                .param("end", Timestamp.from(end))
                .update();
        sql.sql("insert into booking (id, slot_id, patient_id, status, version, idempotency_key) "
                        + "values (:id, :slot, :patient, :status, 0, :key)")
                .param("id", appointmentId)
                .param("slot", slotId)
                .param("patient", patient)
                .param("status", status)
                .param("key", UUID.randomUUID())
                .update();
        return appointmentId;
    }

    static String bearer(UUID subject, String role) {
        return "Bearer " + TestTokens.sign(TestTokens.claims(subject, role).build());
    }

    static String noteRequest(UUID patient, UUID appointment, String content) {
        return "{\"patientId\":\"%s\",\"appointmentId\":\"%s\",\"content\":\"%s\"}"
                .formatted(patient, appointment, content);
    }

    static String prescriptionRequest(UUID patient, UUID appointment, String medication, String dose,
            String instructions) {
        return ("{\"patientId\":\"%s\",\"appointmentId\":\"%s\",\"medication\":\"%s\","
                + "\"dose\":\"%s\",\"instructions\":\"%s\"}")
                        .formatted(patient, appointment, medication, dose, instructions);
    }
}
