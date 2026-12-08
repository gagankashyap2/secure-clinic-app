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
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Rejects bodies over 16 KB, or 64 KB for a new clinical record: the longest text allowed, with every
 * character escaped, is under that. It counts the bytes read, so a chunked request without a length is limited
 * too. It runs after the security filters, so rejected callers' bodies are not read.
 */
@Component
class RequestSizeLimitFilter extends OncePerRequestFilter {

    private static final int MAX_BYTES = 16 * 1024;
    private static final int MAX_RECORD_BYTES = 64 * 1024;
    private static final Set<String> RECORD_PATHS = Set.of("/api/notes", "/api/prescriptions");
    private static final String TOO_LARGE =
            "{\"title\":\"Content Too Large\",\"status\":413,\"detail\":\"Request body is too large\"}";

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        boolean newRecord = "POST".equals(request.getMethod())
                && RECORD_PATHS.contains(request.getRequestURI().substring(request.getContextPath().length()));
        int limit = newRecord ? MAX_RECORD_BYTES : MAX_BYTES;
        byte[] body = request.getInputStream().readNBytes(limit + 1);
        if (body.length > limit) {
            response.setStatus(HttpStatus.CONTENT_TOO_LARGE.value());
            response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
            response.getWriter().write(TOO_LARGE);
            return;
        }
        chain.doFilter(new BufferedRequest(request, body), response);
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
