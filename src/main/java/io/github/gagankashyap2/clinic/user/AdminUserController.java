package io.github.gagankashyap2.clinic.user;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClientException;

@RestController
@RequestMapping("/api/admin/users")
class AdminUserController {

    record NewAccount(
            // The prefix is reserved by Keycloak for service accounts.
            @NotNull @Pattern(regexp = "(?!service-account-)[a-z0-9._-]{3,64}") String username,
            @NotBlank @Email @Size(max = 254) String email,
            @NotBlank @Size(max = 100) String firstName,
            @NotBlank @Size(max = 100) String lastName,
            @NotNull Role role) {

        @Override
        public String toString() {
            // Spring logs request bodies at debug level; the name and email are personal data.
            return "NewAccount[redacted]";
        }
    }

    record EnabledChange(@NotNull Boolean enabled) {
    }

    record RoleChange(@NotNull Role role) {
    }

    private final AdminUserService users;

    AdminUserController(AdminUserService users) {
        this.users = users;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    AdminUserService.CreatedUser create(@Valid @RequestBody NewAccount account) {
        return users.create(account.username(), account.email(), account.firstName(), account.lastName(),
                account.role());
    }

    @PutMapping("/{id}/enabled")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void setEnabled(Authentication admin, @PathVariable UUID id, @Valid @RequestBody EnabledChange change) {
        users.setEnabled(admin.getName(), id, change.enabled());
    }

    @PutMapping("/{id}/role")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void setRole(Authentication admin, @PathVariable UUID id, @Valid @RequestBody RoleChange change) {
        users.setRole(admin.getName(), id, change.role());
    }

    @ExceptionHandler(RestClientException.class)
    ProblemDetail identityProviderFailed() {
        // Deliberately generic: Keycloak's response is neither returned nor logged.
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_GATEWAY, "Identity provider request failed");
    }
}
