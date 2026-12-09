package io.github.gagankashyap2.clinic;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

/** That no caller can keep the places for files to themselves. Every wait here is bounded. */
@Timeout(value = 1, unit = TimeUnit.MINUTES, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class RequestSizeLimitFilterTest {

    private static final String UPLOAD = "/api/attachments";
    private static final String DOWNLOAD = "/api/attachments/6a1f0c1e-0000-4000-8000-000000000001";
    private static final String EMERGENCY =
            "/api/admin/patients/6a1f0c1e-0000-4000-8000-000000000002/break-glass/attachments/"
                    + "6a1f0c1e-0000-4000-8000-000000000003";

    private final RequestSizeLimitFilter filter = new RequestSizeLimitFilter(Duration.ofMillis(500));
    private final CountDownLatch release = new CountDownLatch(1);
    private final ExecutorService executor = Executors.newCachedThreadPool();

    @AfterEach
    void finish() {
        release.countDown();
        executor.shutdownNow();
        SecurityContextHolder.clearContext();
    }

    @Test
    void aSlowBodyOnARequestForAFileHoldsNoPlace() throws Exception {
        CountDownLatch reading = new CountDownLatch(6);
        for (int i = 0; i < 6; i++) {
            MockHttpServletRequest slow = request("POST", EMERGENCY, held(reading));
            String user = "slow-" + i;
            executor.submit(() -> status(user, slow, () -> { }));
        }
        assertThat(reading.await(10, TimeUnit.SECONDS)).isTrue();

        assertThat(status("someone", request("GET", DOWNLOAD, null), () -> { })).isEqualTo(200);
    }

    @Test
    void oneUserHoldsTwoPlacesAtMostAndLeavesRoomForAnEmergencyRead() throws Exception {
        CountDownLatch holding = new CountDownLatch(2);
        List<Future<Integer>> held = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            held.add(executor.submit(() -> status("greedy", request("GET", DOWNLOAD, null), () -> {
                holding.countDown();
                await(release);
            })));
        }
        assertThat(holding.await(10, TimeUnit.SECONDS)).isTrue();

        assertThat(status("greedy", request("GET", DOWNLOAD, null), () -> { })).isEqualTo(503);
        assertThat(status("greedy", request("POST", UPLOAD, null), () -> { })).isEqualTo(503);
        assertThat(status("admin", request("POST", EMERGENCY, null), () -> { })).isEqualTo(200);

        release.countDown();
        for (Future<Integer> download : held) {
            assertThat(download.get(10, TimeUnit.SECONDS)).isEqualTo(200);
        }
        assertThat(status("greedy", request("GET", DOWNLOAD, null), () -> { })).isEqualTo(200);
    }

    @Test
    void anUploadThatTricklesInIsCutOffAndGivesItsPlaceBack() throws Exception {
        // Three in a row: a place kept by one of them would turn the third away.
        for (int i = 0; i < 3; i++) {
            List<Boolean> passed = new ArrayList<>();
            MockHttpServletRequest slow = request("POST", UPLOAD, trickle(Duration.ofSeconds(5)));
            long started = System.nanoTime();

            assertThat(status("slow", slow, () -> passed.add(true))).isEqualTo(408);

            assertThat(passed).isEmpty();
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(4));
        }
    }

    private int status(String user, MockHttpServletRequest request, Runnable handler) throws Exception {
        SecurityContextHolder.getContext().setAuthentication(new TestingAuthenticationToken(user, null));
        var response = new MockHttpServletResponse();
        filter.doFilter(request, response, (passedOn, answer) -> handler.run());
        return response.getStatus();
    }

    private static MockHttpServletRequest request(String method, String path, ServletInputStream body) {
        MockHttpServletRequest request = new MockHttpServletRequest(method, path) {
            @Override
            public ServletInputStream getInputStream() {
                return body == null ? super.getInputStream() : body;
            }
        };
        return request;
    }

    /** Sends nothing until released. */
    private ServletInputStream held(CountDownLatch reading) {
        return new Body() {
            @Override
            public int read() {
                reading.countDown();
                await(release);
                return -1;
            }
        };
    }

    /** One byte every 20 ms, and an end after a while so that a missing deadline fails instead of hanging. */
    private static ServletInputStream trickle(Duration end) {
        long stop = System.nanoTime() + end.toNanos();
        return new Body() {
            @Override
            public int read() {
                if (System.nanoTime() > stop) {
                    return -1;
                }
                pause();
                return 'x';
            }

            @Override
            public int read(byte[] target, int offset, int length) {
                int next = read();
                if (next < 0) {
                    return -1;
                }
                target[offset] = (byte) next;
                return 1;
            }
        };
    }

    private abstract static class Body extends ServletInputStream {

        @Override
        public boolean isFinished() {
            return false;
        }

        @Override
        public boolean isReady() {
            return true;
        }

        @Override
        public void setReadListener(ReadListener listener) {
            throw new UnsupportedOperationException();
        }
    }

    private static void pause() {
        try {
            Thread.sleep(20);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(20, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Not released");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        }
    }
}
