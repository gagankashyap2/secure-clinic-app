package io.github.gagankashyap2.clinic.audit;

import io.github.gagankashyap2.clinic.user.Role;
import java.util.Arrays;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

/** Who is asking: the token's subject and clinic roles. Both are null when there is no signed-in user. */
public record Actor(UUID id, String role) {

    static Actor current() {
        Authentication user = SecurityContextHolder.getContext().getAuthentication();
        if (user == null) {
            return new Actor(null, null);
        }
        var held = user.getAuthorities().stream().map(GrantedAuthority::getAuthority).collect(Collectors.toSet());
        String roles = Arrays.stream(Role.values())
                .map(Role::name)
                .filter(name -> held.contains("ROLE_" + name))
                .collect(Collectors.joining(","));
        return new Actor(uuid(user.getName()), roles.isEmpty() ? null : roles);
    }

    /** The user id of a signed-in caller; a token whose subject is not one is refused. */
    public static UUID requireId(Authentication user) {
        UUID id = uuid(user.getName());
        if (id == null) {
            throw new AuditedRefusal(HttpStatus.FORBIDDEN, "Invalid user identity", AuditAction.REQUEST, null, null,
                    "IDENTITY");
        }
        return id;
    }

    private static UUID uuid(String value) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException notAnId) {
            return null;
        }
    }
}
