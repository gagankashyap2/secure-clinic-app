package io.github.gagankashyap2.clinic.audit;

import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/** Runs the timer that writes the counted denials. */
@Configuration
@EnableScheduling
class AuditConfiguration {
}
