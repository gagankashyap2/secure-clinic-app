package io.github.gagankashyap2.clinic.record;

import io.github.gagankashyap2.clinic.appointment.AcceptedAppointmentAccess;
import io.github.gagankashyap2.clinic.audit.AuditAction;
import io.github.gagankashyap2.clinic.audit.AuditLog;
import io.github.gagankashyap2.clinic.consent.ConsentService;
import io.github.gagankashyap2.clinic.record.ClinicalRecordService.CreatedRecord;
import io.github.gagankashyap2.clinic.storage.ObjectStore;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * Attached files, under the same rules as notes. A file is encrypted before it leaves for the store, and a
 * whole file is decrypted and its tag verified before any byte of it is returned.
 */
@Service
class AttachmentService {

    /** The tag AES-GCM adds to the ciphertext. */
    private static final int TAG_BYTES = 16;

    record AttachmentView(UUID id, Instant createdAt, String contentType, int size) {

        @Override
        public String toString() {
            return "AttachmentView[redacted]";
        }
    }

    record FileContent(UUID id, FileType type, byte[] bytes) {

        @Override
        public String toString() {
            return "FileContent[redacted]";
        }
    }

    private final AcceptedAppointmentAccess appointments;
    private final AttachmentRepository attachments;
    private final NoteRepository notes;
    private final PrescriptionRepository prescriptions;
    private final ClinicalRecordCrypto crypto;
    private final ConsentService consents;
    private final AuditLog audit;
    private final ObjectStore store;

    AttachmentService(AcceptedAppointmentAccess appointments, AttachmentRepository attachments, NoteRepository notes,
            PrescriptionRepository prescriptions, ClinicalRecordCrypto crypto, ConsentService consents,
            AuditLog audit, ObjectStore store) {
        this.appointments = appointments;
        this.attachments = attachments;
        this.notes = notes;
        this.prescriptions = prescriptions;
        this.crypto = crypto;
        this.consents = consents;
        this.audit = audit;
        this.store = store;
    }

    /**
     * Booking lock, store, row, audit entry last. If anything after the store fails, the object stays
     * behind: its data key was only in the row that rolled back, so nobody can read it. Nothing is deleted,
     * because a failure to record the audit head comes after the commit.
     */
    @Transactional
    CreatedRecord create(UUID doctorId, UUID idempotencyKey, UUID patientId, UUID appointmentId, byte[] content) {
        ClinicalRecordService.requireIdentifiers(patientId, appointmentId);
        FileType type = FileType.of(content)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNSUPPORTED_MEDIA_TYPE,
                        "Unsupported file type"));
        notes.lockDoctor(doctorId.toString());
        Optional<Attachment> earlier = attachments.findByDoctorIdAndIdempotencyKey(doctorId, idempotencyKey);
        if (earlier.isPresent()) {
            Attachment attachment = earlier.get();
            CreatedRecord same = ClinicalRecordService.replayed(attachment, patientId, appointmentId,
                    MessageDigest.isEqual(decrypted(attachment), content));
            audit.allowed(AuditAction.ATTACHMENT_WRITE, patientId, same.id(), "REPLAY", 1);
            return same;
        }
        if (notes.findByDoctorIdAndIdempotencyKey(doctorId, idempotencyKey).isPresent()
                || prescriptions.findByDoctorIdAndIdempotencyKey(doctorId, idempotencyKey).isPresent()) {
            throw ClinicalRecordService.keyReused();
        }
        if (!appointments.lockForWriting(appointmentId, patientId, doctorId)) {
            throw ClinicalRecordService.noAppointment(AuditAction.ATTACHMENT_WRITE, patientId, appointmentId);
        }

        UUID id = UUID.randomUUID();
        Instant createdAt = ClinicalRecordService.now();
        var envelope = crypto.encryptContent(RecordType.ATTACHMENT, id, patientId, content);
        store.put(id.toString(), envelope.fields().get(ClinicalRecordCrypto.CONTENT).ciphertext());
        attachments.save(new Attachment(id, patientId, doctorId, appointmentId, idempotencyKey, createdAt, envelope,
                type, content.length));
        audit.allowed(AuditAction.ATTACHMENT_WRITE, patientId, id);
        return new CreatedRecord(id, createdAt);
    }

    @Transactional
    List<AttachmentView> listFor(UUID patientId, Pageable page) {
        return listed(patientId, page);
    }

    @Transactional
    FileContent fileFor(UUID patientId, UUID id) {
        return one(patientId, id);
    }

    // A doctor's reads: consent first, so that without it nothing is learnt about the file.

    @Transactional
    List<AttachmentView> listForDoctor(UUID doctorId, UUID patientId, Pageable page) {
        consents.require(patientId, doctorId, AuditAction.ATTACHMENT_LIST, null);
        return listed(patientId, page);
    }

    @Transactional
    FileContent fileForDoctor(UUID doctorId, UUID patientId, UUID id) {
        consents.require(patientId, doctorId, AuditAction.ATTACHMENT_READ, id);
        return one(patientId, id);
    }

    /** Not audited: the caller records the access in its own transaction. */
    List<AttachmentView> views(UUID patientId, Pageable page) {
        return attachments.findByPatientIdOrderByCreatedAtDescIdAsc(patientId, page).stream()
                .map(attachment -> new AttachmentView(attachment.getId(), attachment.getCreatedAt(),
                        attachment.getContentType(), attachment.getSizeBytes()))
                .toList();
    }

    /** Not audited, as above. */
    FileContent open(Attachment attachment) {
        byte[] content = decrypted(attachment);
        // The type comes from the authenticated content, not from the column beside it.
        FileType type = FileType.of(content).orElseThrow(ClinicalRecordCryptoException::new);
        return new FileContent(attachment.getId(), type, content);
    }

    private List<AttachmentView> listed(UUID patientId, Pageable page) {
        List<AttachmentView> views = views(patientId, page);
        audit.allowed(AuditAction.ATTACHMENT_LIST, patientId, null);
        return views;
    }

    private FileContent one(UUID patientId, UUID id) {
        FileContent file = open(attachments.findByIdAndPatientId(id, patientId)
                .orElseThrow(() -> ClinicalRecordService.noRecord(AuditAction.ATTACHMENT_READ, patientId, id)));
        audit.allowed(AuditAction.ATTACHMENT_READ, patientId, id);
        return file;
    }

    private byte[] decrypted(Attachment attachment) {
        // A missing object is a damaged record, like a changed one.
        byte[] ciphertext = store.get(attachment.getId().toString(), attachment.getSizeBytes() + TAG_BYTES)
                .orElseThrow(ClinicalRecordCryptoException::new);
        return crypto.decryptContent(RecordType.ATTACHMENT, attachment.getId(), attachment.getPatientId(),
                attachment.envelope(ciphertext));
    }
}
