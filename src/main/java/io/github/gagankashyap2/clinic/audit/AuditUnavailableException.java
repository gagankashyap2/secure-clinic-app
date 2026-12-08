package io.github.gagankashyap2.clinic.audit;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * The entry could not be written and anchored, so nothing may be returned. {@link #committed()} tells
 * whether the entry is in the log all the same, with only the head file left behind.
 */
public final class AuditUnavailableException extends ResponseStatusException {

    private static final long serialVersionUID = 1L;

    private final boolean committed;

    AuditUnavailableException(boolean committed) {
        super(HttpStatus.SERVICE_UNAVAILABLE, "Audit log unavailable");
        this.committed = committed;
    }

    boolean committed() {
        return committed;
    }
}
