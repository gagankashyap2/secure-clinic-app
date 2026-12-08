package io.github.gagankashyap2.clinic.record;

import io.github.gagankashyap2.clinic.record.ClinicalRecordCrypto.Envelope;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

@Entity
@Table(name = "notes")
class Note extends EncryptedClinicalRecord {

    @Column(name = "content_nonce", nullable = false)
    private byte[] contentNonce;

    @Column(name = "content_ciphertext", nullable = false)
    private byte[] contentCiphertext;

    protected Note() {
    }

    Note(UUID id, UUID patientId, UUID doctorId, UUID appointmentId, UUID idempotencyKey, Instant createdAt,
            Envelope envelope) {
        super(id, patientId, doctorId, appointmentId, idempotencyKey, createdAt, envelope);
        contentNonce = envelope.fields().get("content").nonce();
        contentCiphertext = envelope.fields().get("content").ciphertext();
    }

    Envelope envelope() {
        return envelope(Map.of("content", new EncryptedField(contentNonce, contentCiphertext)));
    }
}
