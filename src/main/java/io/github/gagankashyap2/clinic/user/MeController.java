package io.github.gagankashyap2.clinic.user;

import java.util.List;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
class MeController {

    record Me(String id, String username, List<String> roles) {

        @Override
        public String toString() {
            // Spring logs response bodies at debug level; the username is personal data.
            return "Me[id=" + id + "]";
        }
    }

    @GetMapping("/api/me")
    Me me(JwtAuthenticationToken authentication) {
        List<String> roles = authentication.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .filter(authority -> authority.startsWith("ROLE_"))
                .map(authority -> authority.substring("ROLE_".length()))
                .toList();
        return new Me(authentication.getName(),
                authentication.getToken().getClaimAsString("preferred_username"), roles);
    }
}
