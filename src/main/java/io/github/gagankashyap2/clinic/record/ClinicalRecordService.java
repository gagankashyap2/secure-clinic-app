package io.github.gagankashyap2.clinic.record;

import io.github.gagankashyap2.clinic.appointment.AcceptedAppointmentAccess;
import io.github.gagankashyap2.clinic.audit.AuditAction;
import io.github.gagankashyap2.clinic.audit.AuditLog;
import io.github.gagankashyap2.clinic.audit.AuditedRefusal;
import io.github.gagankashyap2.clinic.consent.ConsentService;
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

    private final ConsentService consents;
    private final AuditLog audit;
    private final AttachmentRepository attachments;

    ClinicalRecordService(AcceptedAppointmentAccess appointments, NoteRepository notes,
            PrescriptionRepository prescriptions,
            ClinicalRecordCrypto crypto, ConsentService consents, AuditLog audit,
            AttachmentRepository attachments) {
        this.attachments = attachments;
        this.consents = consents;
        this.audit = audit;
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
            CreatedRecord same = replayed(note, patientId, appointmentId, decrypted(note).equals(fields));
            audit.allowed(AuditAction.NOTE_WRITE, patientId, same.id(), "REPLAY", 1);
            return same;
        }
        if (prescriptions.findByDoctorIdAndIdempotencyKey(doctorId, idempotencyKey).isPresent()
                || attachments.findByDoctorIdAndIdempotencyKey(doctorId, idempotencyKey).isPresent()) {
            throw keyReused();
        }
        requireWritableAppointment(AuditAction.NOTE_WRITE, doctorId, patientId, appointmentId);

        UUID id = UUID.randomUUID();
        Instant createdAt = now();
        var envelope = crypto.encrypt(RecordType.NOTE, id, patientId, fields);
        notes.save(new Note(id, patientId, doctorId, appointmentId, idempotencyKey, createdAt, envelope));
        audit.allowed(AuditAction.NOTE_WRITE, patientId, id);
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
            CreatedRecord same =
                    replayed(prescription, patientId, appointmentId, decrypted(prescription).equals(fields));
            audit.allowed(AuditAction.PRESCRIPTION_WRITE, patientId, same.id(), "REPLAY", 1);
            return same;
        }
        if (notes.findByDoctorIdAndIdempotencyKey(doctorId, idempotencyKey).isPresent()
                || attachments.findByDoctorIdAndIdempotencyKey(doctorId, idempotencyKey).isPresent()) {
            throw keyReused();
        }
        requireWritableAppointment(AuditAction.PRESCRIPTION_WRITE, doctorId, patientId, appointmentId);

        UUID id = UUID.randomUUID();
        Instant createdAt = now();
        var envelope = crypto.encrypt(RecordType.PRESCRIPTION, id, patientId, fields);
        prescriptions.save(
                new Prescription(id, patientId, doctorId, appointmentId, idempotencyKey, createdAt, envelope));
        audit.allowed(AuditAction.PRESCRIPTION_WRITE, patientId, id);
        return new CreatedRecord(id, createdAt);
    }

    // Reads write their audit entry, so these transactions are not read-only.

    @Transactional
    List<NoteView> notesFor(UUID patientId, Pageable page) {
        return listedNotes(patientId, page);
    }

    @Transactional
    NoteView noteFor(UUID patientId, UUID id) {
        return oneNote(patientId, id);
    }

    @Transactional
    List<PrescriptionView> prescriptionsFor(UUID patientId, Pageable page) {
        return listedPrescriptions(patientId, page);
    }

    @Transactional
    PrescriptionView prescriptionFor(UUID patientId, UUID id) {
        return onePrescription(patientId, id);
    }

    // A doctor's reads: consent first, so that without it nothing is learnt about the record.

    @Transactional
    List<NoteView> notesForDoctor(UUID doctorId, UUID patientId, Pageable page) {
        consents.require(patientId, doctorId, AuditAction.NOTE_LIST, null);
        return listedNotes(patientId, page);
    }

    @Transactional
    NoteView noteForDoctor(UUID doctorId, UUID patientId, UUID id) {
        consents.require(patientId, doctorId, AuditAction.NOTE_READ, id);
        return oneNote(patientId, id);
    }

    @Transactional
    List<PrescriptionView> prescriptionsForDoctor(UUID doctorId, UUID patientId, Pageable page) {
        consents.require(patientId, doctorId, AuditAction.PRESCRIPTION_LIST, null);
        return listedPrescriptions(patientId, page);
    }

    @Transactional
    PrescriptionView prescriptionForDoctor(UUID doctorId, UUID patientId, UUID id) {
        consents.require(patientId, doctorId, AuditAction.PRESCRIPTION_READ, id);
        return onePrescription(patientId, id);
    }

    /** Decrypted and not audited: the caller records the access in its own transaction. */
    List<NoteView> noteViews(UUID patientId, Pageable page) {
        return notes.findByPatientIdOrderByCreatedAtDescIdAsc(patientId, page).stream()
                .map(this::noteView)
                .toList();
    }

    List<PrescriptionView> prescriptionViews(UUID patientId, Pageable page) {
        return prescriptions.findByPatientIdOrderByCreatedAtDescIdAsc(patientId, page).stream()
                .map(this::prescriptionView)
                .toList();
    }

    private List<NoteView> listedNotes(UUID patientId, Pageable page) {
        List<NoteView> views = noteViews(patientId, page);
        audit.allowed(AuditAction.NOTE_LIST, patientId, null);
        return views;
    }

    private NoteView oneNote(UUID patientId, UUID id) {
        NoteView view = noteView(notes.findByIdAndPatientId(id, patientId)
                .orElseThrow(() -> noRecord(AuditAction.NOTE_READ, patientId, id)));
        audit.allowed(AuditAction.NOTE_READ, patientId, id);
        return view;
    }

    private List<PrescriptionView> listedPrescriptions(UUID patientId, Pageable page) {
        List<PrescriptionView> views = prescriptionViews(patientId, page);
        audit.allowed(AuditAction.PRESCRIPTION_LIST, patientId, null);
        return views;
    }

    private PrescriptionView onePrescription(UUID patientId, UUID id) {
        PrescriptionView view = prescriptionView(prescriptions.findByIdAndPatientId(id, patientId)
                .orElseThrow(() -> noRecord(AuditAction.PRESCRIPTION_READ, patientId, id)));
        audit.allowed(AuditAction.PRESCRIPTION_READ, patientId, id);
        return view;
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
    static CreatedRecord replayed(EncryptedClinicalRecord earlier, UUID patientId, UUID appointmentId,
            boolean sameText) {
        if (!sameText || !earlier.getPatientId().equals(patientId)
                || !earlier.getAppointmentId().equals(appointmentId)) {
            throw keyReused();
        }
        return new CreatedRecord(earlier.getId(), earlier.getCreatedAt());
    }

    private void requireWritableAppointment(AuditAction action, UUID doctorId, UUID patientId, UUID appointmentId) {
        if (!appointments.lockForWriting(appointmentId, patientId, doctorId)) {
            throw noAppointment(action, patientId, appointmentId);
        }
    }

    static AuditedRefusal noAppointment(AuditAction action, UUID patientId, UUID appointmentId) {
        return new AuditedRefusal(HttpStatus.NOT_FOUND, "No accepted appointment", action, patientId,
                appointmentId, "NO_APPOINTMENT");
    }

    /** The database keeps microseconds; a replay must answer with the same time. */
    static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MICROS);
    }

    static ResponseStatusException keyReused() {
        return new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT,
                "Idempotency key was used for another request");
    }

    static AuditedRefusal noRecord(AuditAction action, UUID patientId, UUID id) {
        return new AuditedRefusal(HttpStatus.NOT_FOUND, "No such record", action, patientId, id, "NO_RECORD");
    }

    static void requireIdentifiers(UUID patientId, UUID appointmentId) {
        if (patientId == null || appointmentId == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid request");
        }
    }

    /**
     * The limit counts characters (Unicode code points). Text UTF-8 cannot carry (a lone surrogate) would
     * be stored altered, so it is refused.
     */
    static void requireText(String value, int maximum) {
        if (value == null || value.isBlank() || value.codePointCount(0, value.length()) > maximum
                || !StandardCharsets.UTF_8.newEncoder().canEncode(value)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid request");
        }
    }
}
