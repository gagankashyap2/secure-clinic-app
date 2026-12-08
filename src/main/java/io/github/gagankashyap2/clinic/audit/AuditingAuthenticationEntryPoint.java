package io.github.gagankashyap2.clinic.audit;

import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.oauth2.server.resource.web.BearerTokenAuthenticationEntryPoint;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.stereotype.Component;

/**
 * Records a request without a valid token, then answers 401 as before. All of them are one kind of
 * denial: nothing of the token or the request is kept, so a flood becomes one counted entry a minute.
 */
@Component
public class AuditingAuthenticationEntryPoint implements AuthenticationEntryPoint {

    private final DenialRecorder denials;
    private final AuthenticationEntryPoint answer = new BearerTokenAuthenticationEntryPoint();

    AuditingAuthenticationEntryPoint(DenialRecorder denials) {
        this.denials = denials;
    }

    @Override
    public void commence(HttpServletRequest request, HttpServletResponse response, AuthenticationException failure)
            throws IOException, ServletException {
        denials.recordUnauthenticated();
        answer.commence(request, response, failure);
    }
}
