package io.github.gagankashyap2.clinic.audit;

/** What was done or attempted. The name is stored and hashed, so do not rename one. */
public enum AuditAction {
    NOTE_WRITE,
    NOTE_READ,
    NOTE_LIST,
    PRESCRIPTION_WRITE,
    PRESCRIPTION_READ,
    PRESCRIPTION_LIST,
    KEY_ROTATION,
    CONSENT_GRANT,
    CONSENT_REVOKE,
    CONSENT_LIST,
    BREAK_GLASS,
    BREAK_GLASS_LIST,
    USER_CREATE,
    USER_ENABLE,
    USER_DISABLE,
    USER_ROLE,
    AUDIT_VERIFY,
    AUDIT_REANCHOR,
    /** A refused request that matches none of the above. */
    REQUEST
}
