package io.github.gagankashyap2.clinic.note;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

/** The HTTP behaviour of the client against a stand-in server on this machine. */
@ExtendWith(OutputCaptureExtension.class)
class NvidiaLlmClientTest {

    private record Reply(int status, String body, String location) {

        private Reply(int status, String body) {
            this(status, body, null);
        }
    }

    private static final String KEY = "fake-key-for-tests";
    private static final String ANSWER = """
            {"id":"x","choices":[{"index":0,"message":{"role":"assistant","content":" marker-summary ",\
            "reasoning_content":"marker-reasoning"},"finish_reason":"stop"}],"usage":{"total_tokens":3}}""";

    private final Queue<Reply> replies = new ArrayDeque<>();
    private final List<String> requests = new ArrayList<>();
    private final List<String> credentials = new ArrayList<>();
    private final AtomicInteger attempts = new AtomicInteger();
    private final CountDownLatch release = new CountDownLatch(1);
    private HttpServer server;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            requests.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            credentials.add(exchange.getRequestHeaders().getFirst("Authorization"));
            Reply reply = replies.poll();
            if (reply == null) {
                // No answer at all, until the test ends.
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                exchange.close();
                return;
            }
            byte[] body = reply.body().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            if (reply.location() != null) {
                exchange.getResponseHeaders().add("Location", reply.location());
            }
            exchange.sendResponseHeaders(reply.status(), body.length == 0 ? -1 : body.length);
            try (var out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
    }

    @AfterEach
    void stop() {
        release.countDown();
        server.stop(0);
    }

    @Test
    void sendsTheExpectedRequestAndReturnsOnlyTheContent() {
        replies.add(new Reply(200, ANSWER));

        assertThat(client().complete("system text", "note text")).isEqualTo("marker-summary");

        assertThat(credentials).containsExactly("Bearer " + KEY);
        JsonMapper json = new JsonMapper();
        assertThat(json.readTree(requests.getFirst())).isEqualTo(json.readTree("""
                {"model":"fake-model-for-tests",
                 "messages":[{"role":"system","content":"system text"},{"role":"user","content":"note text"}],
                 "max_tokens":400,"temperature":0.0,"stream":false,
                 "chat_template_kwargs":{"enable_thinking":false}}"""));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"choices\":[{\"message\":{\"content\":\"\",\"reasoning_content\":\"marker-reasoning\"},"
                    + "\"finish_reason\":\"stop\"}]}",
            "{\"choices\":[{\"message\":{\"content\":null},\"finish_reason\":\"stop\"}]}",
            "{\"choices\":[{}]}",
            "{\"choices\":[]}",
            "{}",
            "marker-upstream is not JSON"})
    void anAnswerWithoutContentIsABadGateway(String body) {
        replies.add(new Reply(200, body));

        assertBadGateway(client());
        assertThat(requests).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"length\"", "\"content_filter\"", "\"tool_calls\"", "null"})
    void anUnfinishedAnswerIsABadGateway(String finishReason) {
        replies.add(new Reply(200, ANSWER.replace("\"stop\"", finishReason)));

        assertBadGateway(client());
        assertThat(requests).hasSize(1);
    }

    @Test
    void readsAnAnswerOfUpTo64Kilobytes() {
        replies.add(new Reply(200, padded(64 * 1024)));
        assertThat(client().complete("system", "note")).isEqualTo("marker-summary");

        replies.add(new Reply(200, padded(64 * 1024 + 1)));
        assertBadGateway(client());
        assertThat(requests).hasSize(2);
    }

    @ParameterizedTest
    @ValueSource(ints = {301, 302, 303, 307, 308})
    void neverFollowsARedirect(int status) {
        List<String> redirected = new CopyOnWriteArrayList<>();
        server.createContext("/elsewhere", exchange -> {
            redirected.add(exchange.getRequestMethod());
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        replies.add(new Reply(status, "", "/elsewhere"));

        assertBadGateway(client());
        assertThat(requests).hasSize(1);
        assertThat(redirected).isEmpty();
    }

    // Valid JSON of exactly this many bytes: white space after the answer.
    private static String padded(int bytes) {
        return ANSWER + " ".repeat(bytes - ANSWER.getBytes(StandardCharsets.UTF_8).length);
    }

    @ParameterizedTest
    @ValueSource(ints = {429, 502, 503})
    void retriesOnceAfterATemporaryStatus(int status) {
        replies.add(new Reply(status, "marker-upstream"));
        replies.add(new Reply(200, ANSWER));

        assertThat(client().complete("system", "note")).isEqualTo("marker-summary");
        assertThat(requests).hasSize(2);
    }

    @Test
    void givesUpAfterOneRetry() {
        replies.add(new Reply(503, "marker-upstream"));
        replies.add(new Reply(503, "marker-upstream"));
        replies.add(new Reply(200, ANSWER));

        assertBadGateway(client());
        assertThat(requests).hasSize(2);
    }

    @ParameterizedTest
    @ValueSource(ints = {302, 400, 401, 500, 504})
    void doesNotRetryOtherStatuses(int status) {
        replies.add(new Reply(status, "marker-upstream"));
        replies.add(new Reply(200, ANSWER));

        assertBadGateway(client());
        assertThat(requests).hasSize(1);
    }

    @Test
    void doesNotRetryWhenTheAnswerTimesOut() {
        assertBadGateway(client());
        assertThat(attempts).hasValue(1);
    }

    @Test
    void retriesOnceWhenTheConnectionFails() throws IOException {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            closedPort = socket.getLocalPort();
        }

        assertBadGateway(client(closedPort, KEY));
        assertThat(attempts).hasValue(2);
    }

    @Test
    void aKeyTheHeaderCannotCarryDoesNotShowInTheError() {
        assertBadGateway(client(server.getAddress().getPort(), "marker-key\nsecond-line"));
        assertThat(requests).isEmpty();
    }

    @Test
    void logsNothingFromTheRequestOrTheAnswerEvenAtTrace(CapturedOutput output) {
        Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        Logger web = (Logger) LoggerFactory.getLogger("org.springframework.web");
        Level rootLevel = root.getLevel();
        Level webLevel = web.getLevel();
        root.setLevel(Level.TRACE);
        web.setLevel(Level.TRACE);
        try {
            replies.add(new Reply(429, "marker-upstream"));
            replies.add(new Reply(200, ANSWER));
            client().complete("marker-prompt", "marker-note");
            replies.add(new Reply(200, "marker-upstream is not JSON"));
            assertBadGateway(client());
        } finally {
            root.setLevel(rootLevel);
            web.setLevel(webLevel);
        }

        // The redacted form shows that the body logging this guards against did run.
        assertThat(output.getAll())
                .contains("ChatRequest[redacted]")
                .doesNotContain("marker-", KEY);
    }

    private static void assertBadGateway(NvidiaLlmClient client) {
        assertThatThrownBy(() -> client.complete("marker-prompt", "marker-note"))
                .isInstanceOfSatisfying(ResponseStatusException.class, refusal -> {
                    assertThat(refusal.getStatusCode().value()).isEqualTo(502);
                    assertThat(refusal.getReason()).isEqualTo("Summary service failed");
                    assertThat(refusal.getCause()).isNull();
                });
    }

    private NvidiaLlmClient client() {
        return client(server.getAddress().getPort(), KEY);
    }

    private NvidiaLlmClient client(int port, String key) {
        ClientHttpRequestFactory requestsFactory =
                NvidiaLlmClient.requestFactory(Duration.ofSeconds(5), Duration.ofSeconds(1));
        return new NvidiaLlmClient("http://127.0.0.1:" + port + "/v1", (uri, method) -> {
            attempts.incrementAndGet();
            return requestsFactory.createRequest(uri, method);
        }, key, "fake-model-for-tests");
    }
}
