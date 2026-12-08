package io.github.gagankashyap2.clinic;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Semaphore;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Rejects bodies over 16 KB, or 64 KB for a new clinical record (the longest text allowed, with every
 * character escaped, is under that), or 5 MiB for a new attachment. It counts the bytes read, so a chunked
 * request without a length is limited too. It runs after the security filters, so rejected callers' bodies
 * are not read.
 *
 * <p>A file is held in memory whole, so at most four requests that carry or return one run at a time.
 */
@Component
class RequestSizeLimitFilter extends OncePerRequestFilter {

    private static final int MAX_BYTES = 16 * 1024;
    private static final int MAX_RECORD_BYTES = 64 * 1024;
    private static final int MAX_FILE_BYTES = 5 * 1024 * 1024;
    private static final int CONCURRENT_FILES = 4;
    private static final Set<String> RECORD_PATHS = Set.of("/api/notes", "/api/prescriptions");
    // Matched as the controllers match them, so that an encoded path gets the same limits.
    private static final RequestMatcher UPLOAD = route(HttpMethod.POST, "/api/attachments");
    private static final List<RequestMatcher> DOWNLOADS = List.of(
            route(HttpMethod.GET, "/api/attachments/{id}"),
            route(HttpMethod.GET, "/api/doctor/patients/{patientId}/attachments/{id}"),
            route(HttpMethod.POST, "/api/admin/patients/{patientId}/break-glass/attachments/{id}"));
    private static final String TOO_LARGE =
            "{\"title\":\"Content Too Large\",\"status\":413,\"detail\":\"Request body is too large\"}";
    private static final String BUSY =
            "{\"title\":\"Service Unavailable\",\"status\":503,\"detail\":\"Service temporarily unavailable\"}";

    private final Semaphore files = new Semaphore(CONCURRENT_FILES);

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        boolean upload = UPLOAD.matches(request);
        if (!upload && DOWNLOADS.stream().noneMatch(route -> route.matches(request))) {
            boolean newRecord = "POST".equals(request.getMethod())
                    && RECORD_PATHS.contains(request.getRequestURI().substring(request.getContextPath().length()));
            limited(request, response, chain, newRecord ? MAX_RECORD_BYTES : MAX_BYTES);
            return;
        }
        if (!files.tryAcquire()) {
            problem(response, HttpStatus.SERVICE_UNAVAILABLE, BUSY);
            return;
        }
        try {
            limited(request, response, chain, upload ? MAX_FILE_BYTES : MAX_BYTES);
        } finally {
            files.release();
        }
    }

    private static void limited(HttpServletRequest request, HttpServletResponse response, FilterChain chain, int limit)
            throws ServletException, IOException {
        byte[] body = request.getInputStream().readNBytes(limit + 1);
        if (body.length > limit) {
            problem(response, HttpStatus.CONTENT_TOO_LARGE, TOO_LARGE);
            return;
        }
        chain.doFilter(new BufferedRequest(request, body), response);
    }

    private static void problem(HttpServletResponse response, HttpStatus status, String body) throws IOException {
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        response.getWriter().write(body);
    }

    private static RequestMatcher route(HttpMethod method, String pattern) {
        return PathPatternRequestMatcher.withDefaults().matcher(method, pattern);
    }

    private static final class BufferedRequest extends HttpServletRequestWrapper {

        private final ServletInputStream body;

        private BufferedRequest(HttpServletRequest request, byte[] bytes) {
            super(request);
            ByteArrayInputStream buffer = new ByteArrayInputStream(bytes);
            this.body = new ServletInputStream() {
                @Override
                public int read() {
                    return buffer.read();
                }

                @Override
                public int read(byte[] target, int offset, int length) {
                    return buffer.read(target, offset, length);
                }

                @Override
                public boolean isFinished() {
                    return buffer.available() == 0;
                }

                @Override
                public boolean isReady() {
                    return true;
                }

                @Override
                public void setReadListener(ReadListener listener) {
                    throw new UnsupportedOperationException("The API reads request bodies synchronously");
                }
            };
        }

        @Override
        public ServletInputStream getInputStream() {
            return body;
        }
    }
}
