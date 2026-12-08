package io.github.gagankashyap2.clinic.record;

import java.io.InputStream;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/** Parses sensitive bodies here: the framework's parse errors quote the input and would reach the log. */
final class RequestBodies {

    private RequestBodies() {
    }

    static <T> T read(JsonMapper json, InputStream body, Class<T> type) {
        try {
            T request = json.readValue(body, type);
            if (request != null) {
                return request;
            }
        } catch (JacksonException invalid) {
            // Reported below, without the parser's message.
        }
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid request");
    }
}
