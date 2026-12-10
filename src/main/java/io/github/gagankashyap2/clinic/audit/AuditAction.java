package io.github.gagankashyap2.clinic.audit;

/** What was done or attempted. The name is stored and hashed, so do not rename one. */
public enum AuditAction {
    NOTE_WRITE,
    NOTE_READ,
    NOTE_LIST,
    PRESCRIPTION_WRITE,
    PRESCRIPTION_READ,
    PRESCRIPTION_LIST,
    ATTACHMENT_WRITE,
    ATTACHMENT_READ,
    ATTACHMENT_LIST,
    KEY_ROTATION,
    CONSENT_GRANT,
    CONSENT_REVOKE,
    CONSENT_LIST,
    BREAK_GLASS,
    BREAK_GLASS_LIST,
    SLOT_PUBLISH,
    SLOT_REMOVE,
    SLOT_LIST,
    BOOKING_CREATE,
    BOOKING_READ,
    BOOKING_LIST,
    BOOKING_CANCEL,
    BOOKING_ACCEPT,
    BOOKING_REFUSE,
    USER_CREATE,
    USER_ENABLE,
    USER_DISABLE,
    /** A refused request to enable or disable: which of the two is in a body that was not read. */
    USER_SET_ENABLED,
    USER_ROLE,
    AUDIT_VERIFY,
    AUDIT_REANCHOR,
    /** An administrator's export of the log; written before any of it is sent. */
    AUDIT_EXPORT,
    REMINDER_LIST,
    /** A refused request that matches none of the above. */
    REQUEST
}
