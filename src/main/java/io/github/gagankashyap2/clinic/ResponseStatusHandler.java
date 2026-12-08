package io.github.gagankashyap2.clinic;

import io.github.gagankashyap2.clinic.audit.AuditedRefusal;
import io.github.gagankashyap2.clinic.audit.DenialRecorder;
import io.github.gagankashyap2.clinic.record.ClinicalRecordCryptoException;
import io.github.gagankashyap2.clinic.storage.ObjectStoreException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;

/** Tells the client why a request was refused. Every reason in this application is a constant. */
@RestControllerAdvice
class ResponseStatusHandler {

    private final DenialRecorder denials;

    ResponseStatusHandler(DenialRecorder denials) {
        this.denials = denials;
    }

    @ExceptionHandler(ResponseStatusException.class)
    ProblemDetail refused(ResponseStatusException refusal) {
        // The refused request's transaction has rolled back by now.
        if (refusal instanceof AuditedRefusal denial) {
            denials.record(denial.action(), denial.patientId(), denial.targetId(), denial.code());
        }
        return ProblemDetail.forStatusAndDetail(refusal.getStatusCode(), refusal.getReason());
    }

    @ExceptionHandler(ObjectStoreException.class)
    ProblemDetail objectStoreUnavailable() {
        return ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE, "Service temporarily unavailable");
    }

    @ExceptionHandler(ClinicalRecordCryptoException.class)
    ProblemDetail recordCouldNotBeProcessed() {
        return ProblemDetail.forStatusAndDetail(HttpStatus.INTERNAL_SERVER_ERROR,
                "Clinical record could not be processed");
    }
}
