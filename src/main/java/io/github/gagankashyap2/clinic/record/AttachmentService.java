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
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.web.server.ResponseStatusException;

/**
 * Attached files, under the same rules as notes. A file is encrypted before it leaves for the store, and a
 * whole file is decrypted and its tag verified before any byte of it is returned.
 *
 * <p>A read fetches the ciphertext between two transactions: a slow store must not hold the consent lock,
 * which would make the patient's revocation wait, or a database connection. The second transaction checks
 * everything again before it decrypts.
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
    private final TransactionOperations transaction;

    AttachmentService(AcceptedAppointmentAccess appointments, AttachmentRepository attachments, NoteRepository notes,
            PrescriptionRepository prescriptions, ClinicalRecordCrypto crypto, ConsentService consents,
            AuditLog audit, ObjectStore store, TransactionOperations transaction) {
        this.transaction = transaction;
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
                    MessageDigest.isEqual(decrypted(attachment, ciphertext(attachment)), content));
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

    FileContent fileFor(UUID patientId, UUID id) {
        Optional<byte[]> ciphertext = attachments.findByIdAndPatientId(id, patientId).flatMap(this::ciphertext);
        return transaction.execute(status -> one(patientId, id, ciphertext));
    }

    // A doctor's reads: consent first, so that without it nothing is learnt about the file.

    @Transactional
    List<AttachmentView> listForDoctor(UUID doctorId, UUID patientId, Pageable page) {
        consents.require(patientId, doctorId, AuditAction.ATTACHMENT_LIST, null);
        return listed(patientId, page);
    }

    FileContent fileForDoctor(UUID doctorId, UUID patientId, UUID id) {
        // First without waiting on anything: no grant, no look into the store.
        Optional<Attachment> found = transaction.execute(status -> {
            consents.require(patientId, doctorId, AuditAction.ATTACHMENT_READ, id);
            return attachments.findByIdAndPatientId(id, patientId);
        });
        Optional<byte[]> ciphertext = found.flatMap(this::ciphertext);
        // The grant may have been revoked meanwhile.
        return transaction.execute(status -> {
            consents.require(patientId, doctorId, AuditAction.ATTACHMENT_READ, id);
            return one(patientId, id, ciphertext);
        });
    }

    /** Not audited: the caller records the access in its own transaction. */
    List<AttachmentView> views(UUID patientId, Pageable page) {
        return attachments.findByPatientIdOrderByCreatedAtDescIdAsc(patientId, page).stream()
                .map(attachment -> new AttachmentView(attachment.getId(), attachment.getCreatedAt(),
                        attachment.getContentType(), attachment.getSizeBytes()))
                .toList();
    }

    /** What the store holds for a file. To be called outside a transaction on the read paths. */
    Optional<byte[]> ciphertext(Attachment attachment) {
        return store.get(attachment.getId().toString(), attachment.getSizeBytes() + TAG_BYTES);
    }

    /** Not audited, as above. */
    FileContent open(Attachment attachment, Optional<byte[]> ciphertext) {
        byte[] content = decrypted(attachment, ciphertext);
        // The type comes from the authenticated content, not from the column beside it.
        FileType type = FileType.of(content).orElseThrow(ClinicalRecordCryptoException::new);
        return new FileContent(attachment.getId(), type, content);
    }

    private List<AttachmentView> listed(UUID patientId, Pageable page) {
        List<AttachmentView> views = views(patientId, page);
        audit.allowed(AuditAction.ATTACHMENT_LIST, patientId, null);
        return views;
    }

    private FileContent one(UUID patientId, UUID id, Optional<byte[]> ciphertext) {
        FileContent file = open(attachments.findByIdAndPatientId(id, patientId)
                .orElseThrow(() -> ClinicalRecordService.noRecord(AuditAction.ATTACHMENT_READ, patientId, id)),
                ciphertext);
        audit.allowed(AuditAction.ATTACHMENT_READ, patientId, id);
        return file;
    }

    private byte[] decrypted(Attachment attachment, Optional<byte[]> ciphertext) {
        // A missing object is a damaged record, like a changed one.
        return crypto.decryptContent(RecordType.ATTACHMENT, attachment.getId(), attachment.getPatientId(),
                attachment.envelope(ciphertext.orElseThrow(ClinicalRecordCryptoException::new)));
    }
}