package io.github.gagankashyap2.clinic.audit;

import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;

/**
 * Appends to the hash chain. An entry belongs to the transaction of the access it describes; after the
 * commit the head file is advanced, and only then does the caller get its answer.
 */
@Component
public class AuditLog {

    private static final Logger LOG = LoggerFactory.getLogger(AuditLog.class);
    private static final String CORRELATION = AuditLog.class.getName() + ".correlationId";
    // The two-integer form of advisory lock shares no keys with the one-integer locks used elsewhere.
    static final String LOCK = "select 1 from pg_advisory_xact_lock(1129072969, 1)";

    private final JdbcClient sql;
    private final TransactionTemplate ownTransaction;
    private final AuditHead head;
    private final Runnable flush;

    @Autowired
    AuditLog(JdbcClient sql, PlatformTransactionManager transactions,
            @Value("${clinic.audit.head-file}") Path headFile, PendingWrites pending) {
        this(sql, transactions, new AuditHead(headFile), pending::flush);
    }

    AuditLog(JdbcClient sql, PlatformTransactionManager transactions, AuditHead head, Runnable flush) {
        this.sql = sql;
        this.head = head;
        this.flush = flush;
        this.ownTransaction = new TransactionTemplate(transactions);
        this.ownTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    AuditHead head() {
        return head;
    }

    /** An access that happens in the current transaction. It must be the last thing that takes locks. */
    public void allowed(AuditAction action, UUID patientId, UUID targetId) {
        allowed(action, patientId, targetId, null, 1);
    }

    public void allowed(AuditAction action, UUID patientId, UUID targetId, String code, long occurrences) {
        append(Actor.current(), action, AuditOutcome.ALLOWED, patientId, targetId, code, occurrences, now());
    }

    /** For an access that stores its own time: the entry carries the same one, so the two can be compared. */
    public void allowedAt(Instant at, AuditAction action, UUID patientId, UUID targetId, String code) {
        append(Actor.current(), action, AuditOutcome.ALLOWED, patientId, targetId, code, 1,
                at.truncatedTo(ChronoUnit.MICROS));
    }

    /** Written and anchored on its own, for events that no database transaction covers. */
    public void record(AuditAction action, AuditOutcome outcome, UUID targetId, String code) {
        Actor actor = Actor.current();
        ownTransaction.executeWithoutResult(
                status -> append(actor, action, outcome, null, targetId, code, 1, now()));
    }

    void denied(Actor actor, AuditAction action, UUID patientId, UUID targetId, String code, long occurrences) {
        ownTransaction.executeWithoutResult(status -> append(actor, action, AuditOutcome.DENIED, patientId,
                targetId, code, occurrences, now()));
    }

    private static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MICROS);
    }

    private void append(Actor actor, AuditAction action, AuditOutcome outcome, UUID patientId, UUID targetId,
            String code, long occurrences, Instant at) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("An audit entry needs a transaction");
        }
        // Pending writes go first: once the audit lock is held, nothing else may wait for another lock.
        flush.run();
        try {
            sql.sql(LOCK).query(Integer.class).single();
            AuditHead.Link last = lastEntry();
            AuditEntry entry = new AuditEntry(last.sequence() + 1, at, actor.id(), actor.role(), action.name(),
                    outcome.name(), patientId, targetId, correlationId(), code, occurrences, last.hash());
            byte[] hash = entry.hash();
            insert(entry, hash);
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    try {
                        head.advance(new AuditHead.Link(entry.sequence(), hash));
                    } catch (RuntimeException failure) {
                        report(failure);
                        throw new AuditUnavailableException(true);
                    }
                }
            });
        } catch (RuntimeException failure) {
            throw unavailable(failure);
        }
    }

    /** The newest entry, after checking that the log still contains the one the head file names. */
    private AuditHead.Link lastEntry() {
        // Read first: whatever the head names was committed before it was written.
        Optional<AuditHead.Link> anchored = head.read();
        Optional<AuditHead.Link> last = sql.sql("select sequence, hash from audit_log order by sequence desc limit 1")
                .query((row, number) -> new AuditHead.Link(row.getLong("sequence"), row.getBytes("hash")))
                .optional();
        if (anchored.isEmpty()) {
            if (last.isPresent()) {
                throw new IllegalStateException("Audit head file is missing; see the README on re-anchoring");
            }
            // Before the first entry commits, so that a stop right after it is not a missing head.
            head.advance(AuditHead.Link.START);
        } else if (anchored.get().sequence() > 0) {
            boolean present = sql.sql("select hash from audit_log where sequence = :sequence")
                    .param("sequence", anchored.get().sequence())
                    .query((row, number) -> row.getBytes("hash"))
                    .optional()
                    .filter(hash -> MessageDigest.isEqual(hash, anchored.get().hash()))
                    .isPresent();
            if (!present) {
                throw new IllegalStateException("Audit log does not match its head: entries are gone or changed");
            }
        }
        return last.orElse(AuditHead.Link.START);
    }

    private void insert(AuditEntry entry, byte[] hash) {
        sql.sql("insert into audit_log (" + AuditEntry.COLUMNS + ") values (:sequence, :at, :actor, :role, :action, "
                        + ":outcome, :patient, :target, :correlation, :code, :occurrences, :previous, :hash)")
                .param("sequence", entry.sequence())
                .param("at", entry.occurredAt().atOffset(ZoneOffset.UTC))
                .param("actor", entry.actorId())
                .param("role", entry.actorRole())
                .param("action", entry.action())
                .param("outcome", entry.outcome())
                .param("patient", entry.patientId())
                .param("target", entry.targetId())
                .param("correlation", entry.correlationId())
                .param("code", entry.code())
                .param("occurrences", entry.occurrences())
                .param("previous", entry.previousHash())
                .param("hash", hash)
                .update();
    }

    /** The same for every entry of one request. Never taken from the caller. */
    private static UUID correlationId() {
        RequestAttributes request = RequestContextHolder.getRequestAttributes();
        if (request == null) {
            return UUID.randomUUID();
        }
        if (request.getAttribute(CORRELATION, RequestAttributes.SCOPE_REQUEST) instanceof UUID known) {
            return known;
        }
        UUID created = UUID.randomUUID();
        request.setAttribute(CORRELATION, created, RequestAttributes.SCOPE_REQUEST);
        return created;
    }

    private static AuditUnavailableException unavailable(RuntimeException failure) {
        if (failure instanceof AuditUnavailableException known) {
            return known;
        }
        report(failure);
        return new AuditUnavailableException(false);
    }

    private static void report(RuntimeException failure) {
        // Only this application's own constant messages; a database or file message could quote values.
        LOG.error("Audit entry could not be written: {}",
                failure instanceof IllegalStateException ? failure.getMessage() : failure.getClass().getSimpleName());
    }
}
