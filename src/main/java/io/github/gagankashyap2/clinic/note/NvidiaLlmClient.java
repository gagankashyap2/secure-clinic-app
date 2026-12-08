package io.github.gagankashyap2.clinic.note;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

/**
 * NVIDIA's hosted chat completions. Spring logs request and response objects at debug level, so every
 * record that holds text redacts itself.
 */
@Component
class NvidiaLlmClient implements LlmClient {

    static final int MAX_TOKENS = 400;
    static final int MAX_RESPONSE_BYTES = 64 * 1024;

    private static final String BASE_URL = "https://integrate.api.nvidia.com/v1";
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(30);
    private static final JsonMapper JSON = new JsonMapper();

    private record ChatRequest(String model, List<Message> messages, @JsonProperty("max_tokens") int maxTokens,
            double temperature, boolean stream,
            @JsonProperty("chat_template_kwargs") Map<String, Object> chatTemplateKwargs) {

        @Override
        public String toString() {
            return "ChatRequest[redacted]";
        }
    }

    /** Any reasoning field in an answer is not mapped, so it is dropped. */
    private record Message(String role, String content) {

        @Override
        public String toString() {
            return "Message[redacted]";
        }
    }

    private record Choice(Message message, @JsonProperty("finish_reason") String finishReason) {
    }

    private record Completion(List<Choice> choices) {

        @Override
        public String toString() {
            return "Completion[redacted]";
        }
    }

    private record Attempt(String content, boolean retryable) {

        @Override
        public String toString() {
            return "Attempt[redacted]";
        }
    }

    private final RestClient http;
    private final String apiKey;
    private final String model;

    @Autowired
    NvidiaLlmClient(@Value("${clinic.llm.api-key}") String apiKey, @Value("${clinic.llm.model}") String model) {
        this(BASE_URL, requestFactory(CONNECT_TIMEOUT, READ_TIMEOUT), apiKey, model);
    }

    NvidiaLlmClient(String baseUrl, ClientHttpRequestFactory requests, String apiKey, String model) {
        this.http = RestClient.builder().requestFactory(requests).baseUrl(baseUrl).build();
        this.apiKey = apiKey.strip();
        this.model = model.strip();
    }

    static ClientHttpRequestFactory requestFactory(Duration connectTimeout, Duration readTimeout) {
        JdkClientHttpRequestFactory requests = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(connectTimeout)
                // A redirect would take the key and the note somewhere else.
                .followRedirects(HttpClient.Redirect.NEVER)
                .build());
        requests.setReadTimeout(readTimeout);
        return requests;
    }

    @Override
    public String complete(String systemPrompt, String userText) {
        ChatRequest request = new ChatRequest(model,
                List.of(new Message("system", systemPrompt), new Message("user", userText)),
                MAX_TOKENS, 0, false, Map.of("enable_thinking", false));
        Attempt attempt = send(request);
        if (attempt.retryable()) {
            attempt = send(request);
        }
        if (attempt.content() == null || attempt.content().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Summary service failed");
        }
        return attempt.content().strip();
    }

    private Attempt send(ChatRequest request) {
        try {
            return http.post().uri("/chat/completions")
                    .headers(headers -> headers.setBearerAuth(apiKey))
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(request)
                    .exchange((sent, response) -> read(response.getStatusCode().value(), response.getBody()));
        } catch (RuntimeException failure) {
            // Dropped on purpose: these messages can quote the request, the response or the key.
            return new Attempt(null, isConnectFailure(failure));
        }
    }

    private static Attempt read(int status, InputStream body) throws IOException {
        // Closing the stream here also stops the rest of an oversized body from being read.
        try (body) {
            if (status != 200) {
                return new Attempt(null, status == 429 || status == 502 || status == 503);
            }
            byte[] bytes = body.readNBytes(MAX_RESPONSE_BYTES + 1);
            if (bytes.length > MAX_RESPONSE_BYTES) {
                return new Attempt(null, false);
            }
            return new Attempt(content(JSON.readValue(bytes, Completion.class)), false);
        }
    }

    /** The text of a finished answer. One cut off or stopped for another reason is not a summary. */
    private static String content(Completion completion) {
        if (completion == null || completion.choices() == null || completion.choices().isEmpty()) {
            return null;
        }
        Choice choice = completion.choices().getFirst();
        if (choice == null || choice.message() == null || !"stop".equals(choice.finishReason())) {
            return null;
        }
        return choice.message().content();
    }

    private static boolean isConnectFailure(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof ConnectException || cause instanceof HttpConnectTimeoutException) {
                return true;
            }
        }
        return false;
    }
}
