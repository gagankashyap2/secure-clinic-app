package io.github.gagankashyap2.clinic.record;

import io.github.gagankashyap2.clinic.record.ClinicalRecordCrypto.EncryptedField;
import io.github.gagankashyap2.clinic.record.ClinicalRecordCrypto.Envelope;
import jakarta.persistence.Column;
import jakarta.persistence.Id;
import jakarta.persistence.MappedSuperclass;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

@MappedSuperclass
abstract class EncryptedClinicalRecord {

    @Id
    private UUID id;

    @Column(name = "patient_id", nullable = false)
    private UUID patientId;

    @Column(name = "doctor_id", nullable = false)
    private UUID doctorId;

    @Column(name = "appointment_id", nullable = false)
    private UUID appointmentId;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "key_version", nullable = false)
    private int keyVersion;

    @Column(name = "wrapped_dek_nonce", nullable = false)
    private byte[] wrappedDekNonce;

    @Column(name = "wrapped_dek_ciphertext", nullable = false)
    private byte[] wrappedDekCiphertext;

    protected EncryptedClinicalRecord() {
    }

    EncryptedClinicalRecord(UUID id, UUID patientId, UUID doctorId, UUID appointmentId, Instant createdAt,
            Envelope envelope) {
        this.id = id;
        this.patientId = patientId;
        this.doctorId = doctorId;
        this.appointmentId = appointmentId;
        this.createdAt = createdAt;
        this.keyVersion = envelope.keyVersion();
        this.wrappedDekNonce = envelope.wrappedDekNonce();
        this.wrappedDekCiphertext = envelope.wrappedDekCiphertext();
    }

    UUID getId() {
        return id;
    }

    UUID getPatientId() {
        return patientId;
    }

    UUID getDoctorId() {
        return doctorId;
    }

    UUID getAppointmentId() {
        return appointmentId;
    }

    Instant getCreatedAt() {
        return createdAt;
    }

    int getKeyVersion() {
        return keyVersion;
    }

    protected final Envelope envelope(Map<String, EncryptedField> fields) {
        return new Envelope(keyVersion, wrappedDekNonce, wrappedDekCiphertext, fields);
    }

    final void replaceEnvelope(Envelope envelope) {
        this.keyVersion = envelope.keyVersion();
        this.wrappedDekNonce = envelope.wrappedDekNonce();
        this.wrappedDekCiphertext = envelope.wrappedDekCiphertext();
        updateFields(envelope);
    }

    abstract void updateFields(Envelope envelope);
}
