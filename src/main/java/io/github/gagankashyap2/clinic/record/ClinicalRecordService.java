package io.github.gagankashyap2.clinic.record;

import io.github.gagankashyap2.clinic.appointment.AcceptedAppointmentAccess;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
class ClinicalRecordService {

    record CreatedRecord(UUID id, Instant createdAt) {

        @Override
        public String toString() {
            return "CreatedRecord[redacted]";
        }
    }

    record NoteView(UUID id, Instant createdAt, String content) {

        @Override
        public String toString() {
            return "NoteView[redacted]";
        }
    }

    record PrescriptionView(UUID id, Instant createdAt, String medication, String dose, String instructions) {

        @Override
        public String toString() {
            return "PrescriptionView[redacted]";
        }
    }

    private static final int NOTE_MAX = 4000;
    private static final int MEDICATION_MAX = 200;
    private static final int DOSE_MAX = 200;
    private static final int INSTRUCTIONS_MAX = 2000;

    private final AcceptedAppointmentAccess appointments;
    private final NoteRepository notes;
    private final PrescriptionRepository prescriptions;
    private final ClinicalRecordCrypto crypto;

    ClinicalRecordService(AcceptedAppointmentAccess appointments, NoteRepository notes,
            PrescriptionRepository prescriptions,
            ClinicalRecordCrypto crypto) {
        this.appointments = appointments;
        this.notes = notes;
        this.prescriptions = prescriptions;
        this.crypto = crypto;
    }

    /**
     * Repeating a successful request returns its record, even after the write window has closed. The
     * doctor lock makes parallel repeats take turns.
     */
    @Transactional
    CreatedRecord createNote(UUID doctorId, UUID idempotencyKey, UUID patientId, UUID appointmentId,
            String content) {
        requireIdentifiers(patientId, appointmentId);
        requireText(content, NOTE_MAX);
        Map<String, String> fields = Map.of("content", content);
        notes.lockDoctor(doctorId.toString());
        Optional<Note> earlier = notes.findByDoctorIdAndIdempotencyKey(doctorId, idempotencyKey);
        if (earlier.isPresent()) {
            Note note = earlier.get();
            return replayed(note, patientId, appointmentId, decrypted(note).equals(fields));
        }
        if (prescriptions.findByDoctorIdAndIdempotencyKey(doctorId, idempotencyKey).isPresent()) {
            throw keyReused();
        }
        requireWritableAppointment(doctorId, patientId, appointmentId);

        UUID id = UUID.randomUUID();
        Instant createdAt = now();
        var envelope = crypto.encrypt(RecordType.NOTE, id, patientId, fields);
        notes.save(new Note(id, patientId, doctorId, appointmentId, idempotencyKey, createdAt, envelope));
        return new CreatedRecord(id, createdAt);
    }

    @Transactional
    CreatedRecord createPrescription(UUID doctorId, UUID idempotencyKey, UUID patientId, UUID appointmentId,
            String medication, String dose, String instructions) {
        requireIdentifiers(patientId, appointmentId);
        requireText(medication, MEDICATION_MAX);
        requireText(dose, DOSE_MAX);
        requireText(instructions, INSTRUCTIONS_MAX);
        Map<String, String> fields = Map.of("medication", medication, "dose", dose, "instructions", instructions);
        notes.lockDoctor(doctorId.toString());
        Optional<Prescription> earlier = prescriptions.findByDoctorIdAndIdempotencyKey(doctorId, idempotencyKey);
        if (earlier.isPresent()) {
            Prescription prescription = earlier.get();
            return replayed(prescription, patientId, appointmentId, decrypted(prescription).equals(fields));
        }
        if (notes.findByDoctorIdAndIdempotencyKey(doctorId, idempotencyKey).isPresent()) {
            throw keyReused();
        }
        requireWritableAppointment(doctorId, patientId, appointmentId);

        UUID id = UUID.randomUUID();
        Instant createdAt = now();
        var envelope = crypto.encrypt(RecordType.PRESCRIPTION, id, patientId, fields);
        prescriptions.save(
                new Prescription(id, patientId, doctorId, appointmentId, idempotencyKey, createdAt, envelope));
        return new CreatedRecord(id, createdAt);
    }

    @Transactional(readOnly = true)
    List<NoteView> notesFor(UUID patientId, Pageable page) {
        return notes.findByPatientIdOrderByCreatedAtDescIdAsc(patientId, page).stream()
                .map(this::noteView)
                .toList();
    }

    @Transactional(readOnly = true)
    NoteView noteFor(UUID patientId, UUID id) {
        return noteView(notes.findByIdAndPatientId(id, patientId).orElseThrow(ClinicalRecordService::noRecord));
    }

    @Transactional(readOnly = true)
    List<PrescriptionView> prescriptionsFor(UUID patientId, Pageable page) {
        return prescriptions.findByPatientIdOrderByCreatedAtDescIdAsc(patientId, page).stream()
                .map(this::prescriptionView)
                .toList();
    }

    @Transactional(readOnly = true)
    PrescriptionView prescriptionFor(UUID patientId, UUID id) {
        return prescriptionView(
                prescriptions.findByIdAndPatientId(id, patientId).orElseThrow(ClinicalRecordService::noRecord));
    }

    private NoteView noteView(Note note) {
        return new NoteView(note.getId(), note.getCreatedAt(), decrypted(note).get("content"));
    }

    private PrescriptionView prescriptionView(Prescription prescription) {
        Map<String, String> fields = decrypted(prescription);
        return new PrescriptionView(prescription.getId(), prescription.getCreatedAt(),
                fields.get("medication"), fields.get("dose"), fields.get("instructions"));
    }

    private Map<String, String> decrypted(Note note) {
        return crypto.decrypt(RecordType.NOTE, note.getId(), note.getPatientId(), note.envelope());
    }

    private Map<String, String> decrypted(Prescription prescription) {
        return crypto.decrypt(RecordType.PRESCRIPTION, prescription.getId(), prescription.getPatientId(),
                prescription.envelope());
    }

    /** Compared with the decrypted record: a stored hash of short clinical text could be guessed. */
    private static CreatedRecord replayed(EncryptedClinicalRecord earlier, UUID patientId, UUID appointmentId,
            boolean sameText) {
        if (!sameText || !earlier.getPatientId().equals(patientId)
                || !earlier.getAppointmentId().equals(appointmentId)) {
            throw keyReused();
        }
        return new CreatedRecord(earlier.getId(), earlier.getCreatedAt());
    }

    private void requireWritableAppointment(UUID doctorId, UUID patientId, UUID appointmentId) {
        if (!appointments.lockForWriting(appointmentId, patientId, doctorId)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No accepted appointment");
        }
    }

    /** The database keeps microseconds; a replay must answer with the same time. */
    private static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MICROS);
    }

    private static ResponseStatusException keyReused() {
        return new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT,
                "Idempotency key was used for another request");
    }

    private static ResponseStatusException noRecord() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "No such record");
    }

    private static void requireIdentifiers(UUID patientId, UUID appointmentId) {
        if (patientId == null || appointmentId == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid request");
        }
    }

    /** Text UTF-8 cannot carry (a lone surrogate) would be stored altered, so it is refused. */
    private static void requireText(String value, int maximum) {
        if (value == null || value.isBlank() || value.length() > maximum
                || !StandardCharsets.UTF_8.newEncoder().canEncode(value)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid request");
        }
    }
}
