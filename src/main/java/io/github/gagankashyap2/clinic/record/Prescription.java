package io.github.gagankashyap2.clinic.record;

import io.github.gagankashyap2.clinic.record.ClinicalRecordCrypto.Envelope;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

@Entity
@Table(name = "prescriptions")
class Prescription extends EncryptedClinicalRecord {

    @Column(name = "medication_nonce", nullable = false)
    private byte[] medicationNonce;

    @Column(name = "medication_ciphertext", nullable = false)
    private byte[] medicationCiphertext;

    @Column(name = "dose_nonce", nullable = false)
    private byte[] doseNonce;

    @Column(name = "dose_ciphertext", nullable = false)
    private byte[] doseCiphertext;

    @Column(name = "instructions_nonce", nullable = false)
    private byte[] instructionsNonce;

    @Column(name = "instructions_ciphertext", nullable = false)
    private byte[] instructionsCiphertext;

    protected Prescription() {
    }

    Prescription(UUID id, UUID patientId, UUID doctorId, UUID appointmentId, UUID idempotencyKey,
            Instant createdAt, Envelope envelope) {
        super(id, patientId, doctorId, appointmentId, idempotencyKey, createdAt, envelope);
        medicationNonce = envelope.fields().get("medication").nonce();
        medicationCiphertext = envelope.fields().get("medication").ciphertext();
        doseNonce = envelope.fields().get("dose").nonce();
        doseCiphertext = envelope.fields().get("dose").ciphertext();
        instructionsNonce = envelope.fields().get("instructions").nonce();
        instructionsCiphertext = envelope.fields().get("instructions").ciphertext();
    }

    Envelope envelope() {
        return envelope(Map.of(
                "medication", new EncryptedField(medicationNonce, medicationCiphertext),
                "dose", new EncryptedField(doseNonce, doseCiphertext),
                "instructions", new EncryptedField(instructionsNonce, instructionsCiphertext)));
    }
}
