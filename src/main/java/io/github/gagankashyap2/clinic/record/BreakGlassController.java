package io.github.gagankashyap2.clinic.record;

import io.github.gagankashyap2.clinic.appointment.Paging;
import io.github.gagankashyap2.clinic.audit.Actor;
import jakarta.validation.Valid;
import java.io.InputStream;
import java.util.List;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

@RestController
class BreakGlassController {

    record Request(String reason) {

        @Override
        public String toString() {
            return "Request[redacted]";
        }
    }

    private final BreakGlassService breakGlass;
    private final JsonMapper json;

    BreakGlassController(BreakGlassService breakGlass, JsonMapper json) {
        this.breakGlass = breakGlass;
        this.json = json;
    }

    /** The only way an administrator reads clinical data. */
    @PostMapping(path = "/api/admin/patients/{patientId}/break-glass", consumes = MediaType.APPLICATION_JSON_VALUE)
    BreakGlassService.EmergencyRead read(Authentication admin, @PathVariable UUID patientId, InputStream body,
            @Valid Paging paging) {
        Request request = RequestBodies.read(json, body, Request.class);
        return breakGlass.read(Actor.requireId(admin), patientId, request.reason(), paging.pageable());
    }

    @PostMapping(path = "/api/admin/patients/{patientId}/break-glass/attachments/{id}",
            consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<byte[]> file(Authentication admin, @PathVariable UUID patientId, @PathVariable UUID id,
            InputStream body) {
        Request request = RequestBodies.read(json, body, Request.class);
        return AttachmentController.download(
                breakGlass.readFile(Actor.requireId(admin), patientId, id, request.reason()));
    }

    @GetMapping("/api/break-glass")
    List<BreakGlassService.Access> own(Authentication patient, @Valid Paging paging) {
        return breakGlass.of(Actor.requireId(patient), paging.pageable());
    }
}
