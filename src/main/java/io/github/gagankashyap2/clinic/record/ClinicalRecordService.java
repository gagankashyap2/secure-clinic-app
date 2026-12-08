package io.github.gagankashyap2.clinic.record;

import io.github.gagankashyap2.clinic.appointment.AcceptedAppointmentAccess;
import java.time.Instant;
import java.util.List;
import java.util.Map;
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

    @Transactional
    CreatedRecord createNote(UUID doctorId, UUID patientId, UUID appointmentId, String content) {
        requireIdentifiers(doctorId, patientId, appointmentId);
        requireText(content, NOTE_MAX);
        requireAcceptedAppointment(doctorId, patientId, appointmentId);

        UUID id = UUID.randomUUID();
        Instant createdAt = Instant.now();
        var envelope = crypto.encrypt(id, patientId, Map.of("content", content));
        notes.save(new Note(id, patientId, doctorId, appointmentId, createdAt, envelope));
        return new CreatedRecord(id, createdAt);
    }

    @Transactional
    CreatedRecord createPrescription(UUID doctorId, UUID patientId, UUID appointmentId,
            String medication, String dose, String instructions) {
        requireIdentifiers(doctorId, patientId, appointmentId);
        requireText(medication, MEDICATION_MAX);
        requireText(dose, DOSE_MAX);
        requireText(instructions, INSTRUCTIONS_MAX);
        requireAcceptedAppointment(doctorId, patientId, appointmentId);

        UUID id = UUID.randomUUID();
        Instant createdAt = Instant.now();
        var envelope = crypto.encrypt(id, patientId,
                Map.of("medication", medication, "dose", dose, "instructions", instructions));
        prescriptions.save(new Prescription(id, patientId, doctorId, appointmentId, createdAt, envelope));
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
        Note note = notes.findByIdAndPatientId(id, patientId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No such record"));
        return noteView(note);
    }

    @Transactional(readOnly = true)
    List<PrescriptionView> prescriptionsFor(UUID patientId, Pageable page) {
        return prescriptions.findByPatientIdOrderByCreatedAtDescIdAsc(patientId, page).stream()
                .map(this::prescriptionView)
                .toList();
    }

    @Transactional(readOnly = true)
    PrescriptionView prescriptionFor(UUID patientId, UUID id) {
        Prescription prescription = prescriptions.findByIdAndPatientId(id, patientId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No such record"));
        return prescriptionView(prescription);
    }

    private NoteView noteView(Note note) {
        Map<String, String> fields = crypto.decrypt(note.getId(), note.getPatientId(), note.envelope());
        return new NoteView(note.getId(), note.getCreatedAt(), fields.get("content"));
    }

    private PrescriptionView prescriptionView(Prescription prescription) {
        Map<String, String> fields = crypto.decrypt(
                prescription.getId(), prescription.getPatientId(), prescription.envelope());
        return new PrescriptionView(prescription.getId(), prescription.getCreatedAt(),
                fields.get("medication"), fields.get("dose"), fields.get("instructions"));
    }

    private void requireAcceptedAppointment(UUID doctorId, UUID patientId, UUID appointmentId) {
        if (!appointments.matches(appointmentId, patientId, doctorId)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No accepted appointment");
        }
    }

    private static void requireIdentifiers(UUID doctorId, UUID patientId, UUID appointmentId) {
        if (doctorId == null || patientId == null || appointmentId == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid request");
        }
    }

    private static void requireText(String value, int maximum) {
        if (value == null || value.isBlank() || value.length() > maximum) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid request");
        }
    }
}
