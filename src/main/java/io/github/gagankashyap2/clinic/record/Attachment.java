package io.github.gagankashyap2.clinic.record;

import io.github.gagankashyap2.clinic.record.ClinicalRecordCrypto.Envelope;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;

/**
 * An attached file. The row keeps the wrapped data key, the nonce, the type and the size; the ciphertext
 * is in the object store under the row's id. No file name and no hash of the content is kept.
 */
@Entity
@Table(name = "attachments")
class Attachment extends EncryptedClinicalRecord {

    @Column(name = "content_nonce", nullable = false)
    private byte[] contentNonce;

    @Column(name = "content_type", nullable = false)
    private String contentType;

    @Column(name = "size_bytes", nullable = false)
    private int sizeBytes;

    protected Attachment() {
    }

    Attachment(UUID id, UUID patientId, UUID doctorId, UUID appointmentId, UUID idempotencyKey, Instant createdAt,
            Envelope envelope, FileType type, int sizeBytes) {
        super(id, patientId, doctorId, appointmentId, idempotencyKey, createdAt, envelope);
        this.contentNonce = envelope.fields().get(ClinicalRecordCrypto.CONTENT).nonce();
        this.contentType = type.mediaType();
        this.sizeBytes = sizeBytes;
    }

    /** The envelope once the ciphertext has been fetched from the store. */
    Envelope envelope(byte[] ciphertext) {
        return envelope(java.util.Map.of(ClinicalRecordCrypto.CONTENT, new EncryptedField(contentNonce, ciphertext)));
    }

    String getContentType() {
        return contentType;
    }

    int getSizeBytes() {
        return sizeBytes;
    }
}
