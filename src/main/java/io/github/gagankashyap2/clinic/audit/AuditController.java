package io.github.gagankashyap2.clinic.audit;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
class AuditController {

    private final AuditVerifier verifier;
    private final AuditHead head;

    AuditController(JdbcClient sql, AuditLog audit) {
        this.verifier = new AuditVerifier(sql);
        this.head = audit.head();
    }

    /** Answers a verdict and a position only: no entry, and so no patient, reaches the admin. */
    @GetMapping("/api/admin/audit/verify")
    AuditVerifier.Result verify() {
        return verifier.verify(head);
    }
}
