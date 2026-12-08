package io.github.gagankashyap2.clinic.note;

import java.io.InputStream;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

@RestController
class NoteSummaryController {

    record NoteRequest(String note) {

        @Override
        public String toString() {
            return "NoteRequest[redacted]";
        }
    }

    private final NoteSummaryService summaries;
    private final JsonMapper json;

    NoteSummaryController(NoteSummaryService summaries, JsonMapper json) {
        this.summaries = summaries;
        this.json = json;
    }

    // The body is read here: at debug level Spring logs its own parse errors, which can quote the note.
    @PostMapping(path = "/api/notes/summary", consumes = MediaType.APPLICATION_JSON_VALUE)
    NoteSummaryService.Summary summarize(Authentication doctor, InputStream body) {
        NoteRequest request;
        try {
            request = json.readValue(body, NoteRequest.class);
        } catch (JacksonException unreadable) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid request");
        }
        return summaries.summarize(doctor.getName(), request == null ? null : request.note());
    }
}
