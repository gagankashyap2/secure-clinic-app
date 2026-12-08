package io.github.gagankashyap2.clinic.consent;

import io.github.gagankashyap2.clinic.appointment.Paging;
import io.github.gagankashyap2.clinic.audit.Actor;
import jakarta.validation.Valid;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** A patient's own grants. The patient is always the signed-in user. */
@RestController
class ConsentController {

    private final ConsentService consents;

    ConsentController(ConsentService consents) {
        this.consents = consents;
    }

    @PutMapping("/api/consents/{doctorId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void grant(Authentication patient, @PathVariable UUID doctorId) {
        consents.grant(Actor.requireId(patient), doctorId);
    }

    @DeleteMapping("/api/consents/{doctorId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void revoke(Authentication patient, @PathVariable UUID doctorId) {
        consents.revoke(Actor.requireId(patient), doctorId);
    }

    @GetMapping("/api/consents")
    List<ConsentService.Consent> own(Authentication patient, @Valid Paging paging) {
        return consents.of(Actor.requireId(patient), paging.pageable());
    }
}
