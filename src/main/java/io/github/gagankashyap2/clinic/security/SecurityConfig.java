package io.github.gagankashyap2.clinic.security;

import io.github.gagankashyap2.clinic.audit.AuditingAccessDeniedHandler;
import io.github.gagankashyap2.clinic.audit.AuditingAuthenticationEntryPoint;
import io.github.gagankashyap2.clinic.user.Role;
import jakarta.servlet.DispatcherType;
import java.time.Instant;
import java.util.Objects;
import org.springframework.boot.health.actuate.endpoint.HealthEndpoint;
import org.springframework.boot.micrometer.metrics.autoconfigure.export.prometheus.PrometheusScrapeEndpoint;
import org.springframework.boot.security.autoconfigure.actuate.web.servlet.EndpointRequest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimNames;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;

@Configuration
class SecurityConfig {

    // Boot adds validator beans to its signature, issuer, audience and timestamp checks. The timestamp
    // check accepts a token without exp, so both claims are required here.
    @Bean
    OAuth2TokenValidator<Jwt> expiryRequired() {
        return new JwtClaimValidator<Instant>(JwtClaimNames.EXP, Objects::nonNull);
    }

    @Bean
    OAuth2TokenValidator<Jwt> subjectRequired() {
        return new JwtClaimValidator<String>(JwtClaimNames.SUB, subject -> subject != null && !subject.isBlank());
    }

    @Bean
    SecurityFilterChain apiSecurity(HttpSecurity http, AuditingAccessDeniedHandler denied,
            AuditingAuthenticationEntryPoint unauthenticated) {
        JwtAuthenticationConverter jwtConverter = new JwtAuthenticationConverter();
        jwtConverter.setJwtGrantedAuthoritiesConverter(new KeycloakRoleConverter());

        String[] anyRole = {Role.PATIENT.name(), Role.DOCTOR.name(), Role.ADMIN.name()};
        return http
                // The API authenticates by bearer header only, never by cookie, so CSRF cannot apply to it.
                // Anything outside /api stays protected; the cookie repository avoids server sessions.
                .csrf(csrf -> csrf
                        .ignoringRequestMatchers("/api/**")
                        .csrfTokenRepository(new CookieCsrfTokenRepository()))
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(requests -> requests
                        // Lets the original status (such as 400) through instead of turning it into 401.
                        .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                        // The public health answer, status only.
                        .requestMatchers("/healthz").permitAll()
                        // These match on the management port only, which is never published.
                        .requestMatchers(EndpointRequest.to(HealthEndpoint.class, PrometheusScrapeEndpoint.class))
                        .permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/me").hasAnyRole(anyRole)
                        .requestMatchers(HttpMethod.POST, "/api/admin/users").hasRole(Role.ADMIN.name())
                        .requestMatchers(HttpMethod.PUT, "/api/admin/users/{id}/enabled",
                                "/api/admin/users/{id}/role").hasRole(Role.ADMIN.name())
                        .requestMatchers(HttpMethod.POST, "/api/admin/clinical-records/rotate")
                        .hasRole(Role.ADMIN.name())
                        // Appointments. Which slot or booking a caller may touch is checked by the services.
                        .requestMatchers(HttpMethod.POST, "/api/slots", "/api/bookings/{id}/accept",
                                "/api/bookings/{id}/refuse").hasRole(Role.DOCTOR.name())
                        .requestMatchers(HttpMethod.DELETE, "/api/slots/{id}").hasRole(Role.DOCTOR.name())
                        .requestMatchers(HttpMethod.GET, "/api/doctor/slots", "/api/doctor/bookings")
                        .hasRole(Role.DOCTOR.name())
                        .requestMatchers(HttpMethod.GET, "/api/slots", "/api/bookings", "/api/bookings/{id}")
                        .hasRole(Role.PATIENT.name())
                        .requestMatchers(HttpMethod.POST, "/api/bookings", "/api/bookings/{id}/cancel")
                        .hasRole(Role.PATIENT.name())
                        // Clinical records. Whose records a patient sees is checked by the service.
                        .requestMatchers(HttpMethod.POST, "/api/notes", "/api/prescriptions")
                        .hasRole(Role.DOCTOR.name())
                        .requestMatchers(HttpMethod.GET, "/api/notes", "/api/notes/{id}",
                                "/api/prescriptions", "/api/prescriptions/{id}")
                        .hasRole(Role.PATIENT.name())
                        .requestMatchers(HttpMethod.GET, "/api/doctor/patients/{patientId}/notes",
                                "/api/doctor/patients/{patientId}/notes/{id}",
                                "/api/doctor/patients/{patientId}/prescriptions",
                                "/api/doctor/patients/{patientId}/prescriptions/{id}")
                        .hasRole(Role.DOCTOR.name())
                        // Attached files follow the rules of the other clinical records.
                        .requestMatchers(HttpMethod.POST, "/api/attachments").hasRole(Role.DOCTOR.name())
                        .requestMatchers(HttpMethod.GET, "/api/attachments", "/api/attachments/{id}")
                        .hasRole(Role.PATIENT.name())
                        .requestMatchers(HttpMethod.GET, "/api/doctor/patients/{patientId}/attachments",
                                "/api/doctor/patients/{patientId}/attachments/{id}")
                        .hasRole(Role.DOCTOR.name())
                        .requestMatchers(HttpMethod.POST,
                                "/api/admin/patients/{patientId}/break-glass/attachments/{id}")
                        .hasRole(Role.ADMIN.name())
                        // Consent and emergency reads. A doctor's reads also need the patient's grant.
                        .requestMatchers(HttpMethod.PUT, "/api/consents/{doctorId}").hasRole(Role.PATIENT.name())
                        .requestMatchers(HttpMethod.DELETE, "/api/consents/{doctorId}").hasRole(Role.PATIENT.name())
                        .requestMatchers(HttpMethod.GET, "/api/consents", "/api/break-glass")
                        .hasRole(Role.PATIENT.name())
                        .requestMatchers(HttpMethod.POST, "/api/admin/patients/{patientId}/break-glass")
                        .hasRole(Role.ADMIN.name())
                        .requestMatchers(HttpMethod.GET, "/api/admin/audit/verify", "/api/admin/audit/export")
                        .hasRole(Role.ADMIN.name())
                        // Reminders of the caller's own accepted appointments.
                        .requestMatchers(HttpMethod.GET, "/api/reminders")
                        .hasAnyRole(Role.PATIENT.name(), Role.DOCTOR.name())
                        .anyRequest().denyAll())
                // Every 401 and every 403 from these rules is recorded. The resource server's entry point also
                // answers requests that carry no token.
                .exceptionHandling(failures -> failures.accessDeniedHandler(denied))
                .oauth2ResourceServer(server -> server
                        .authenticationEntryPoint(unauthenticated)
                        .accessDeniedHandler(denied)
                        .jwt(jwt -> jwt.jwtAuthenticationConverter(jwtConverter)))
                .build();
    }
}
