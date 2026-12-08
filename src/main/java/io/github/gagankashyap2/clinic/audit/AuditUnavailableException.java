package io.github.gagankashyap2.clinic.audit;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** The entry could not be written and anchored, so nothing may be returned. */
public final class AuditUnavailableException extends ResponseStatusException {

    private static final long serialVersionUID = 1L;

    AuditUnavailableException() {
        super(HttpStatus.SERVICE_UNAVAILABLE, "Audit log unavailable");
    }
}
