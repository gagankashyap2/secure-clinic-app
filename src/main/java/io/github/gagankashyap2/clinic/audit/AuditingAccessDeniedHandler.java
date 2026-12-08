package io.github.gagankashyap2.clinic.audit;

import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpMethod;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.oauth2.server.resource.web.access.BearerTokenAccessDeniedHandler;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.security.web.csrf.CsrfException;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.stereotype.Component;

/**
 * Records a refusal by the role rules, then answers 403 as before. The entry names a known route's
 * action and the ids in its path; the path and query themselves are never stored.
 */
@Component
public class AuditingAccessDeniedHandler implements AccessDeniedHandler {

    private record Route(RequestMatcher matcher, AuditAction action) {

        static Route of(HttpMethod method, String pattern, AuditAction action) {
            return new Route(PathPatternRequestMatcher.withDefaults().matcher(method, pattern), action);
        }
    }

    private static final String OF_PATIENT = "/api/doctor/patients/{patientId}";

    private static final List<Route> ROUTES = List.of(
            Route.of(HttpMethod.POST, "/api/notes", AuditAction.NOTE_WRITE),
            Route.of(HttpMethod.GET, "/api/notes", AuditAction.NOTE_LIST),
            Route.of(HttpMethod.GET, "/api/notes/{id}", AuditAction.NOTE_READ),
            Route.of(HttpMethod.GET, OF_PATIENT + "/notes", AuditAction.NOTE_LIST),
            Route.of(HttpMethod.GET, OF_PATIENT + "/notes/{id}", AuditAction.NOTE_READ),
            Route.of(HttpMethod.POST, "/api/prescriptions", AuditAction.PRESCRIPTION_WRITE),
            Route.of(HttpMethod.GET, "/api/prescriptions", AuditAction.PRESCRIPTION_LIST),
            Route.of(HttpMethod.GET, "/api/prescriptions/{id}", AuditAction.PRESCRIPTION_READ),
            Route.of(HttpMethod.GET, OF_PATIENT + "/prescriptions", AuditAction.PRESCRIPTION_LIST),
            Route.of(HttpMethod.GET, OF_PATIENT + "/prescriptions/{id}", AuditAction.PRESCRIPTION_READ),
            Route.of(HttpMethod.POST, "/api/admin/clinical-records/rotate", AuditAction.KEY_ROTATION),
            Route.of(HttpMethod.PUT, "/api/consents/{id}", AuditAction.CONSENT_GRANT),
            Route.of(HttpMethod.DELETE, "/api/consents/{id}", AuditAction.CONSENT_REVOKE),
            Route.of(HttpMethod.GET, "/api/consents", AuditAction.CONSENT_LIST),
            Route.of(HttpMethod.POST, "/api/admin/patients/{patientId}/break-glass", AuditAction.BREAK_GLASS),
            Route.of(HttpMethod.GET, "/api/break-glass", AuditAction.BREAK_GLASS_LIST),
            Route.of(HttpMethod.POST, "/api/admin/users", AuditAction.USER_CREATE),
            Route.of(HttpMethod.PUT, "/api/admin/users/{id}/enabled", AuditAction.USER_ENABLE),
            Route.of(HttpMethod.PUT, "/api/admin/users/{id}/role", AuditAction.USER_ROLE),
            Route.of(HttpMethod.GET, "/api/admin/audit/verify", AuditAction.AUDIT_VERIFY));

    private final DenialRecorder denials;
    private final AccessDeniedHandler answer = new BearerTokenAccessDeniedHandler();

    AuditingAccessDeniedHandler(DenialRecorder denials) {
        this.denials = denials;
    }

    @Override
    public void handle(HttpServletRequest request, HttpServletResponse response, AccessDeniedException refusal)
            throws IOException, ServletException {
        String code = refusal instanceof CsrfException ? "CSRF" : "ROLE";
        AuditAction action = AuditAction.REQUEST;
        UUID patientId = null;
        UUID targetId = null;
        for (Route route : ROUTES) {
            RequestMatcher.MatchResult match = route.matcher().matcher(request);
            if (match.isMatch()) {
                action = route.action();
                patientId = uuid(match.getVariables().get("patientId"));
                targetId = uuid(match.getVariables().get("id"));
                break;
            }
        }
        denials.record(action, patientId, targetId, code);
        answer.handle(request, response, refusal);
    }

    /** Anything that is not an id stays out of the log. */
    private static UUID uuid(String value) {
        if (value == null) {
            return null;
        }
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException notAnId) {
            return null;
        }
    }
}
