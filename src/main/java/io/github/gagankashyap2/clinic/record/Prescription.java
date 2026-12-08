package io.github.gagankashyap2.clinic.record;

import io.github.gagankashyap2.clinic.record.ClinicalRecordCrypto.EncryptedField;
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

    Prescription(UUID id, UUID patientId, UUID doctorId, UUID appointmentId, Instant createdAt, Envelope envelope) {
        super(id, patientId, doctorId, appointmentId, createdAt, envelope);
        updateFields(envelope);
    }

    Envelope envelope() {
        return envelope(Map.of(
                "medication", new EncryptedField(medicationNonce, medicationCiphertext),
                "dose", new EncryptedField(doseNonce, doseCiphertext),
                "instructions", new EncryptedField(instructionsNonce, instructionsCiphertext)));
    }

    @Override
    void updateFields(Envelope envelope) {
        EncryptedField medication = envelope.fields().get("medication");
        EncryptedField dose = envelope.fields().get("dose");
        EncryptedField instructions = envelope.fields().get("instructions");
        if (medication == null || dose == null || instructions == null) {
            throw new ClinicalRecordCryptoException();
        }
        medicationNonce = medication.nonce();
        medicationCiphertext = medication.ciphertext();
        doseNonce = dose.nonce();
        doseCiphertext = dose.ciphertext();
        instructionsNonce = instructions.nonce();
        instructionsCiphertext = instructions.ciphertext();
    }
}
