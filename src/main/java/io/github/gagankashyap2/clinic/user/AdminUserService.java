package io.github.gagankashyap2.clinic.user;

import io.github.gagankashyap2.clinic.audit.AuditAction;
import io.github.gagankashyap2.clinic.audit.AuditLog;
import io.github.gagankashyap2.clinic.audit.AuditOutcome;
import io.github.gagankashyap2.clinic.audit.AuditedRefusal;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.server.ResponseStatusException;

@Service
class AdminUserService {

    private static final Logger LOG = LoggerFactory.getLogger(AdminUserService.class);
    private static final String SERVICE_ACCOUNT_PREFIX = "service-account-";

    record CreatedUser(UUID id, String username, Role role, String oneTimePassword) {

        @Override
        public String toString() {
            // Spring logs response bodies at debug level.
            return "CreatedUser[id=" + id + ", role=" + role + "]";
        }
    }

    private final KeycloakUserClient keycloak;
    private final SecureRandom random = new SecureRandom();
    // A role change is several Keycloak calls, so changes to one user must not interleave. This holds
    // within one application instance, which is all the project runs.
    private final Object[] roleLocks = Stream.generate(Object::new).limit(64).toArray();

    private final AuditLog audit;

    AdminUserService(KeycloakUserClient keycloak, AuditLog audit) {
        this.keycloak = keycloak;
        this.audit = audit;
    }

    // Keycloak is outside the database transaction: an entry of intent is anchored before a change, and
    // one of its outcome after it. Without an outcome, whether the change happened is unknown.

    CreatedUser create(String username, String email, String firstName, String lastName, Role role) {
        byte[] bytes = new byte[18];
        random.nextBytes(bytes);
        String password = Base64.getUrlEncoder().encodeToString(bytes);
        audit.record(AuditAction.USER_CREATE, AuditOutcome.INTENT, null, role.name());
        UUID id = null;
        try {
            id = keycloak.create(new KeycloakUserClient.NewUser(username, email, firstName, lastName, true,
                    List.of("UPDATE_PASSWORD"),
                    List.of(new KeycloakUserClient.Credential("password", password, true))));
            keycloak.setRole(id, role);
        } catch (RuntimeException failure) {
            if (id != null) {
                deleteOrphan(id);
            }
            outcome(AuditAction.USER_CREATE, AuditOutcome.FAILED, id, role.name());
            throw failure;
        }
        outcome(AuditAction.USER_CREATE, AuditOutcome.SUCCEEDED, id, role.name());
        return new CreatedUser(id, username, role, password);
    }

    void setEnabled(String actorId, UUID id, boolean enabled) {
        AuditAction action = enabled ? AuditAction.USER_ENABLE : AuditAction.USER_DISABLE;
        requireModifiable(actorId, id, action);
        audited(action, id, null, () -> {
            keycloak.setEnabled(id, enabled);
            if (!enabled) {
                keycloak.logout(id);
            }
        });
    }

    void setRole(String actorId, UUID id, Role role) {
        requireModifiable(actorId, id, AuditAction.USER_ROLE);
        synchronized (roleLocks[Math.floorMod(id.hashCode(), roleLocks.length)]) {
            audited(AuditAction.USER_ROLE, id, role.name(), () -> keycloak.setRole(id, role));
        }
    }

    private void audited(AuditAction action, UUID id, String code, Runnable change) {
        audit.record(action, AuditOutcome.INTENT, id, code);
        try {
            change.run();
        } catch (RuntimeException failure) {
            outcome(action, AuditOutcome.FAILED, id, code);
            throw failure;
        }
        outcome(action, AuditOutcome.SUCCEEDED, id, code);
    }

    /** The change has happened or failed by now, so a log that cannot be written must not alter the answer. */
    private void outcome(AuditAction action, AuditOutcome outcome, UUID id, String code) {
        try {
            audit.record(action, outcome, id, code);
        } catch (RuntimeException unwritten) {
            LOG.error("The outcome of a user change is missing from the audit log; its intent entry stands");
        }
    }

    /** Never throws, so the caller still sees why creation failed. */
    private void deleteOrphan(UUID id) {
        try {
            keycloak.delete(id);
        } catch (RuntimeException cleanup) {
            // Only the id and status: the exception message can quote Keycloak's response.
            String status = cleanup instanceof RestClientResponseException response
                    ? String.valueOf(response.getStatusCode().value())
                    : "no response";
            LOG.error("Orphaned user {} was not deleted after a failed creation, status: {}", id, status);
        }
    }

    /** An admin may change someone else, and never a service account. */
    private void requireModifiable(String actorId, UUID id, AuditAction action) {
        if (id.toString().equals(actorId)) {
            throw new AuditedRefusal(HttpStatus.FORBIDDEN, "Admins cannot modify their own account", action, null,
                    id, "SELF");
        }
        KeycloakUserClient.ExistingUser user = keycloak.find(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No such user"));
        if (user.username().startsWith(SERVICE_ACCOUNT_PREFIX)) {
            throw new AuditedRefusal(HttpStatus.FORBIDDEN, "Service accounts cannot be modified", action, null, id,
                    "SERVICE_ACCOUNT");
        }
    }
}
