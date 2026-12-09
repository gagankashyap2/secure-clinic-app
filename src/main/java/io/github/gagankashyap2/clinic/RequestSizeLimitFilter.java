package io.github.gagankashyap2.clinic;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Semaphore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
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
 * <p>A file is held in memory whole, so at most four requests that carry or return one run at a time, and
 * at most two of one user's, so that no single user can take them all. A request for a file takes its place
 * only after its small body has arrived. An upload takes it first, and must arrive within a total time.
 */
@Component
class RequestSizeLimitFilter extends OncePerRequestFilter {

    private static final int MAX_BYTES = 16 * 1024;
    private static final int MAX_RECORD_BYTES = 64 * 1024;
    private static final int MAX_FILE_BYTES = 5 * 1024 * 1024;
    private static final int CONCURRENT_FILES = 4;
    private static final int CONCURRENT_FILES_PER_USER = 2;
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
    private static final String TOO_SLOW =
            "{\"title\":\"Request Timeout\",\"status\":408,\"detail\":\"Request body took too long\"}";

    private final Semaphore files = new Semaphore(CONCURRENT_FILES);
    private final ConcurrentMap<String, Integer> filesByUser = new ConcurrentHashMap<>();
    private final long uploadNanos;

    RequestSizeLimitFilter(@Value("${clinic.attachments.upload-deadline:60s}") Duration uploadDeadline) {
        this.uploadNanos = uploadDeadline.toNanos();
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        boolean upload = UPLOAD.matches(request);
        if (!upload && DOWNLOADS.stream().noneMatch(route -> route.matches(request))) {
            boolean newRecord = "POST".equals(request.getMethod())
                    && RECORD_PATHS.contains(request.getRequestURI().substring(request.getContextPath().length()));
            int limit = newRecord ? MAX_RECORD_BYTES : MAX_BYTES;
            byte[] body = request.getInputStream().readNBytes(limit + 1);
            pass(request, response, chain, body, limit);
            return;
        }
        // Read before a place is taken: a caller who sends it slowly holds none.
        byte[] small = upload ? null : request.getInputStream().readNBytes(MAX_BYTES + 1);
        String user = user();
        if (!acquire(user)) {
            problem(response, HttpStatus.SERVICE_UNAVAILABLE, BUSY);
            return;
        }
        try {
            if (!upload) {
                pass(request, response, chain, small, MAX_BYTES);
                return;
            }
            byte[] file = readInTime(request.getInputStream());
            if (file == null) {
                response.setHeader("Connection", "close");
                problem(response, HttpStatus.REQUEST_TIMEOUT, TOO_SLOW);
                return;
            }
            pass(request, response, chain, file, MAX_FILE_BYTES);
        } finally {
            release(user);
        }
    }

    private static void pass(HttpServletRequest request, HttpServletResponse response, FilterChain chain, byte[] body,
            int limit) throws ServletException, IOException {
        if (body.length > limit) {
            problem(response, HttpStatus.CONTENT_TOO_LARGE, TOO_LARGE);
            return;
        }
        chain.doFilter(new BufferedRequest(request, body), response);
    }

    /**
     * The upload, with one byte over the limit at most, or null if it did not arrive in time. The time is
     * checked between reads; one read that gets nothing is ended by the server's own connection timeout.
     */
    private byte[] readInTime(InputStream input) throws IOException {
        long started = System.nanoTime();
        ByteArrayOutputStream received = new ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        while (received.size() <= MAX_FILE_BYTES) {
            int read = input.read(chunk, 0, Math.min(chunk.length, MAX_FILE_BYTES + 1 - received.size()));
            if (read < 0) {
                break;
            }
            received.write(chunk, 0, read);
            if (System.nanoTime() - started > uploadNanos) {
                return null;
            }
        }
        return received.toByteArray();
    }

    /** The token's subject: this filter runs after authentication. */
    private static String user() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        return authentication == null ? "" : authentication.getName();
    }

    private boolean acquire(String user) {
        boolean[] own = {false};
        filesByUser.compute(user, (name, held) -> {
            int now = held == null ? 0 : held;
            own[0] = now < CONCURRENT_FILES_PER_USER;
            return own[0] ? Integer.valueOf(now + 1) : held;
        });
        if (!own[0]) {
            return false;
        }
        if (!files.tryAcquire()) {
            releaseOwn(user);
            return false;
        }
        return true;
    }

    private void release(String user) {
        files.release();
        releaseOwn(user);
    }

    private void releaseOwn(String user) {
        filesByUser.computeIfPresent(user, (name, held) -> held == 1 ? null : held - 1);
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
