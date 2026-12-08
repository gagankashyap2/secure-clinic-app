package io.github.gagankashyap2.clinic.audit;

import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * A refused access. It rolls the request's transaction back; the denial is recorded afterwards, and the
 * answer is the same whether or not recording succeeds.
 */
public class AuditedRefusal extends ResponseStatusException {

    private static final long serialVersionUID = 1L;

    private final AuditAction action;
    private final UUID patientId;
    private final UUID targetId;
    private final String code;

    public AuditedRefusal(HttpStatus status, String detail, AuditAction action, UUID patientId, UUID targetId,
            String code) {
        super(status, detail);
        this.action = action;
        this.patientId = patientId;
        this.targetId = targetId;
        this.code = code;
    }

    public AuditAction action() {
        return action;
    }

    public UUID patientId() {
        return patientId;
    }

    public UUID targetId() {
        return targetId;
    }

    public String code() {
        return code;
    }
}
