package io.github.gagankashyap2.clinic.audit;

/** The name is stored and hashed, so do not rename one. */
public enum AuditOutcome {
    ALLOWED,
    DENIED,
    /** Written before a change in Keycloak; without a later outcome the result is unknown. */
    INTENT,
    SUCCEEDED,
    /** The change did not complete; part of it may have been applied. */
    FAILED
}
