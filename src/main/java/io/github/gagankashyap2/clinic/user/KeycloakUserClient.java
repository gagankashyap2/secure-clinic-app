package io.github.gagankashyap2.clinic.user;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;

/** The only Keycloak Admin API calls the application makes. */
@Component
class KeycloakUserClient {

    private static final String REALM = "clinic";
    private static final String CLIENT_ID = "clinic-admin-service";
    private static final String USERS = "/admin/realms/" + REALM + "/users";
    private static final String USER = USERS + "/{id}";
    private static final String REALM_ROLES = USER + "/role-mappings/realm";
    private static final ParameterizedTypeReference<List<RealmRole>> ROLE_LIST = new ParameterizedTypeReference<>() {
    };

    record NewUser(String username, String email, String firstName, String lastName, boolean enabled,
            List<String> requiredActions, List<Credential> credentials) {

        @Override
        public String toString() {
            return "NewUser[redacted]";
        }
    }

    /** The only field of an existing user the application needs. */
    record ExistingUser(String username) {

        @Override
        public String toString() {
            return "ExistingUser[redacted]";
        }
    }

    record Credential(String type, String value, boolean temporary) {

        @Override
        public String toString() {
            // Spring logs request bodies at debug level.
            return "Credential[redacted]";
        }
    }

    private record RealmRole(String id, String name) {
    }

    private record AccessToken(@JsonProperty("access_token") String value) {

        @Override
        public String toString() {
            return "AccessToken[redacted]";
        }
    }

    private final RestClient http;
    private final String clientSecret;

    KeycloakUserClient(@Value("${clinic.keycloak.url}") String url,
            @Value("${clinic.keycloak.client-secret}") String clientSecret) {
        JdkClientHttpRequestFactory requests = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5))
                .build());
        requests.setReadTimeout(Duration.ofSeconds(10));
        this.http = RestClient.builder().requestFactory(requests).baseUrl(url).build();
        this.clientSecret = clientSecret;
    }

    UUID create(NewUser user) {
        String token = token();
        try {
            URI location = http.post().uri(USERS)
                    .headers(headers -> headers.setBearerAuth(token))
                    .body(user)
                    .retrieve()
                    .toBodilessEntity()
                    .getHeaders()
                    .getLocation();
            String path = location.getPath();
            return UUID.fromString(path.substring(path.lastIndexOf('/') + 1));
        } catch (HttpClientErrorException.Conflict conflict) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Username or email already exists");
        }
    }

    Optional<ExistingUser> find(UUID id) {
        String token = token();
        try {
            return Optional.ofNullable(http.get().uri(USER, id)
                    .headers(headers -> headers.setBearerAuth(token))
                    .retrieve()
                    .body(ExistingUser.class));
        } catch (HttpClientErrorException.NotFound notFound) {
            return Optional.empty();
        }
    }

    /** Sends the one field that changes; Keycloak leaves the rest of the profile as it is. */
    void setEnabled(UUID id, boolean enabled) {
        String token = token();
        http.put().uri(USER, id)
                .headers(headers -> headers.setBearerAuth(token))
                .body(Map.of("enabled", enabled))
                .retrieve()
                .toBodilessEntity();
    }

    /** Ends every session of the user, so earlier refresh tokens stop working for good. */
    void logout(UUID id) {
        String token = token();
        http.post().uri(USER + "/logout", id)
                .headers(headers -> headers.setBearerAuth(token))
                .retrieve()
                .toBodilessEntity();
    }

    void delete(UUID id) {
        String token = token();
        http.delete().uri(USER, id)
                .headers(headers -> headers.setBearerAuth(token))
                .retrieve()
                .toBodilessEntity();
    }

    /** Makes {@code role} the user's only clinic role. Old roles go first, so a failure grants nothing extra. */
    void setRole(UUID id, Role role) {
        String token = token();
        List<RealmRole> current = roles(token, REALM_ROLES, id);
        List<RealmRole> obsolete = current.stream()
                .filter(held -> Arrays.stream(Role.values()).anyMatch(clinic -> clinic.name().equals(held.name())))
                .filter(held -> !held.name().equals(role.name()))
                .toList();
        if (!obsolete.isEmpty()) {
            changeRoles(token, HttpMethod.DELETE, id, obsolete);
        }
        if (current.stream().noneMatch(held -> held.name().equals(role.name()))) {
            // Listing assignable roles needs only manage-users; reading a role by name needs more.
            RealmRole wanted = roles(token, REALM_ROLES + "/available", id).stream()
                    .filter(available -> available.name().equals(role.name()))
                    .findFirst()
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Role is not available"));
            changeRoles(token, HttpMethod.POST, id, List.of(wanted));
        }
    }

    private List<RealmRole> roles(String token, String path, UUID id) {
        return http.get().uri(path, id)
                .headers(headers -> headers.setBearerAuth(token))
                .retrieve()
                .body(ROLE_LIST);
    }

    private void changeRoles(String token, HttpMethod method, UUID id, List<RealmRole> roles) {
        http.method(method).uri(REALM_ROLES, id)
                .headers(headers -> headers.setBearerAuth(token))
                .body(roles)
                .retrieve()
                .toBodilessEntity();
    }

    private String token() {
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("grant_type", "client_credentials");
        return http.post().uri("/realms/" + REALM + "/protocol/openid-connect/token")
                // Basic auth keeps the secret out of the body, which Spring logs at debug level.
                .headers(headers -> headers.setBasicAuth(CLIENT_ID, clientSecret))
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .body(form)
                .retrieve()
                .body(AccessToken.class)
                .value();
    }
}
