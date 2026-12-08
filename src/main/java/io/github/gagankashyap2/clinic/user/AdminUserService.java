package io.github.gagankashyap2.clinic.user;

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

    AdminUserService(KeycloakUserClient keycloak) {
        this.keycloak = keycloak;
    }

    CreatedUser create(String username, String email, String firstName, String lastName, Role role) {
        byte[] bytes = new byte[18];
        random.nextBytes(bytes);
        String password = Base64.getUrlEncoder().encodeToString(bytes);
        UUID id = keycloak.create(new KeycloakUserClient.NewUser(username, email, firstName, lastName, true,
                List.of("UPDATE_PASSWORD"),
                List.of(new KeycloakUserClient.Credential("password", password, true))));
        try {
            keycloak.setRole(id, role);
        } catch (RuntimeException failure) {
            deleteOrphan(id);
            throw failure;
        }
        return new CreatedUser(id, username, role, password);
    }

    void setEnabled(String actorId, UUID id, boolean enabled) {
        requireModifiable(actorId, id);
        keycloak.setEnabled(id, enabled);
        if (!enabled) {
            keycloak.logout(id);
        }
    }

    void setRole(String actorId, UUID id, Role role) {
        requireModifiable(actorId, id);
        synchronized (roleLocks[Math.floorMod(id.hashCode(), roleLocks.length)]) {
            keycloak.setRole(id, role);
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
    private void requireModifiable(String actorId, UUID id) {
        if (id.toString().equals(actorId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Admins cannot modify their own account");
        }
        KeycloakUserClient.ExistingUser user = keycloak.find(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No such user"));
        if (user.username().startsWith(SERVICE_ACCOUNT_PREFIX)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Service accounts cannot be modified");
        }
    }
}
