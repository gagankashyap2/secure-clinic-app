package io.github.gagankashyap2.clinic;

import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;

/** Tells the client why a request was refused. Every reason in this application is a constant. */
@RestControllerAdvice
class ResponseStatusHandler {

    @ExceptionHandler(ResponseStatusException.class)
    ProblemDetail refused(ResponseStatusException refusal) {
        return ProblemDetail.forStatusAndDetail(refusal.getStatusCode(), refusal.getReason());
    }
}
