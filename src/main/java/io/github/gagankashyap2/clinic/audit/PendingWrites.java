package io.github.gagankashyap2.clinic.audit;

import jakarta.persistence.EntityManager;
import org.springframework.stereotype.Repository;

/**
 * Flushes what the access has changed but not yet sent to the database. A repository, so that a refused
 * write surfaces as Spring's data access exception, as it does at commit, and not as Hibernate's own.
 */
@Repository
class PendingWrites {

    private final EntityManager entities;

    PendingWrites(EntityManager entities) {
        this.entities = entities;
    }

    void flush() {
        entities.flush();
    }
}
