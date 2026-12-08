package io.github.gagankashyap2.clinic.record;

import java.io.InputStream;
import java.util.List;
import java.util.UUID;
import io.github.gagankashyap2.clinic.appointment.Paging;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

@RestController
class ClinicalRecordController {

    record NewNote(UUID patientId, UUID appointmentId, String content) {

        @Override
        public String toString() {
            return "NewNote[redacted]";
        }
    }

    record NewPrescription(UUID patientId, UUID appointmentId, String medication, String dose, String instructions) {

        @Override
        public String toString() {
            return "NewPrescription[redacted]";
        }
    }

    private final ClinicalRecordService records;
    private final JsonMapper json;

    ClinicalRecordController(ClinicalRecordService records, JsonMapper json) {
        this.records = records;
        this.json = json;
    }

    @PostMapping(path = "/api/notes", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    ClinicalRecordService.CreatedRecord createNote(Authentication doctor, InputStream body) {
        NewNote request = read(body, NewNote.class);
        return records.createNote(id(doctor), request == null ? null : request.patientId(),
                request == null ? null : request.appointmentId(), request == null ? null : request.content());
    }

    @GetMapping("/api/notes")
    List<ClinicalRecordService.NoteView> notes(Authentication patient, @Valid Paging paging) {
        return records.notesFor(id(patient), paging.pageable());
    }

    @GetMapping("/api/notes/{id}")
    ClinicalRecordService.NoteView note(Authentication patient, @PathVariable UUID id) {
        return records.noteFor(id(patient), id);
    }

    @PostMapping(path = "/api/prescriptions", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    ClinicalRecordService.CreatedRecord createPrescription(Authentication doctor, InputStream body) {
        NewPrescription request = read(body, NewPrescription.class);
        return records.createPrescription(id(doctor), request == null ? null : request.patientId(),
                request == null ? null : request.appointmentId(), request == null ? null : request.medication(),
                request == null ? null : request.dose(), request == null ? null : request.instructions());
    }

    @GetMapping("/api/prescriptions")
    List<ClinicalRecordService.PrescriptionView> prescriptions(Authentication patient, @Valid Paging paging) {
        return records.prescriptionsFor(id(patient), paging.pageable());
    }

    @GetMapping("/api/prescriptions/{id}")
    ClinicalRecordService.PrescriptionView prescription(Authentication patient, @PathVariable UUID id) {
        return records.prescriptionFor(id(patient), id);
    }

    private <T> T read(InputStream body, Class<T> type) {
        try {
            return json.readValue(body, type);
        } catch (JacksonException invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid request");
        }
    }

    private static UUID id(Authentication user) {
        try {
            return UUID.fromString(user.getName());
        } catch (IllegalArgumentException invalidSubject) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Invalid user identity");
        }
    }
}
