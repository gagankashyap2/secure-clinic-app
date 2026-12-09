package io.github.gagankashyap2.clinic.record;

import io.github.gagankashyap2.clinic.appointment.Paging;
import io.github.gagankashyap2.clinic.audit.Actor;
import jakarta.validation.Valid;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** A file is the raw request or response body; there is no multipart and no file name from the caller. */
@RestController
class AttachmentController {

    private final AttachmentService attachments;

    AttachmentController(AttachmentService attachments) {
        this.attachments = attachments;
    }

    @PostMapping(path = "/api/attachments", consumes = MediaType.APPLICATION_OCTET_STREAM_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    ClinicalRecordService.CreatedRecord create(Authentication doctor,
            @RequestHeader("Idempotency-Key") UUID idempotencyKey, @RequestParam String patientId,
            @RequestParam String appointmentId, InputStream body) throws IOException {
        return attachments.create(id(doctor), idempotencyKey, uuid(patientId), uuid(appointmentId),
                body.readAllBytes());
    }

    /** Parsed here: Spring's conversion error quotes the value, and is logged at debug level. */
    private static UUID uuid(String value) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException notAnId) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid request");
        }
    }

    @GetMapping("/api/attachments")
    List<AttachmentService.AttachmentView> list(Authentication patient, @Valid Paging paging) {
        return attachments.listFor(id(patient), paging.pageable());
    }

    @GetMapping("/api/attachments/{id}")
    ResponseEntity<byte[]> file(Authentication patient, @PathVariable UUID id) {
        return download(attachments.fileFor(id(patient), id));
    }

    @GetMapping("/api/doctor/patients/{patientId}/attachments")
    List<AttachmentService.AttachmentView> patientList(Authentication doctor, @PathVariable UUID patientId,
            @Valid Paging paging) {
        return attachments.listForDoctor(id(doctor), patientId, paging.pageable());
    }

    @GetMapping("/api/doctor/patients/{patientId}/attachments/{id}")
    ResponseEntity<byte[]> patientFile(Authentication doctor, @PathVariable UUID patientId, @PathVariable UUID id) {
        return download(attachments.fileForDoctor(id(doctor), patientId, id));
    }

    /** Always saved, never shown or run by a browser; the name is made here. */
    static ResponseEntity<byte[]> download(AttachmentService.FileContent file) {
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(file.type().mediaType()))
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename("attachment-" + file.id() + "." + file.type().extension())
                        .build()
                        .toString())
                .header("X-Content-Type-Options", "nosniff")
                .header("Content-Security-Policy", "sandbox")
                .cacheControl(CacheControl.noStore())
                .body(file.bytes());
    }

    private static UUID id(Authentication user) {
        return Actor.requireId(user);
    }
}
