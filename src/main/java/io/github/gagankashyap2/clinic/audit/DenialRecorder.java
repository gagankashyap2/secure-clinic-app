package io.github.gagankashyap2.clinic.audit;

import jakarta.annotation.PreDestroy;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Records every denial. The first of a kind is written at once; identical ones in the following minute
 * are counted and written as one entry when the minute ends, or at shutdown. A count leaves memory only
 * once it is in the log, so a failed write is retried. A process that is killed loses what it had not
 * yet written.
 */
@Component
public class DenialRecorder {

    private static final Logger LOG = LoggerFactory.getLogger(DenialRecorder.class);
    private static final int CAPACITY = 1000;
    private static final int SHUTDOWN_ATTEMPTS = 3;

    private record Kind(Actor actor, AuditAction action, UUID patientId, UUID targetId, String code) {
    }

    private static final class Window {

        private final Instant started;
        private long unwritten;

        private Window(Instant started) {
            this.started = started;
        }
    }

    private final AuditLog audit;
    private final Duration window;
    private final Clock clock;
    private final int capacity;
    private final Map<Kind, Window> windows = new LinkedHashMap<>();
    private final Object flushing = new Object();

    @Autowired
    DenialRecorder(AuditLog audit, @Value("${clinic.audit.denial-window}") Duration window) {
        this(audit, window, Clock.systemUTC(), CAPACITY);
    }

    DenialRecorder(AuditLog audit, Duration window, Clock clock, int capacity) {
        this.audit = audit;
        this.window = window;
        this.clock = clock;
        this.capacity = capacity;
    }

    /** Never throws: the caller is refused whether or not this can be written. */
    public void record(AuditAction action, UUID patientId, UUID targetId, String code) {
        count(new Kind(Actor.current(), action, patientId, targetId, code));
    }

    /** One kind for every request without a valid token. */
    void recordUnauthenticated() {
        count(new Kind(new Actor(null, null), AuditAction.REQUEST, null, null, "UNAUTHENTICATED"));
    }

    private void count(Kind kind) {
        if (isFull(kind)) {
            makeRoom();
        }
        long carried = 0;
        Instant now = clock.instant();
        synchronized (windows) {
            Window current = windows.get(kind);
            if (current != null && !ended(current, now)) {
                current.unwritten++;
                return;
            }
            if (current == null && windows.size() >= capacity) {
                // Only while nothing can be written.
                windows.computeIfAbsent(combined(kind), absent -> new Window(now)).unwritten++;
                return;
            }
            if (current != null) {
                carried = current.unwritten;
                windows.remove(kind);
            }
            windows.put(kind, new Window(now));
        }
        if (carried > 0 && !write(kind, carried)) {
            keep(kind, carried, now);
        }
        if (!write(kind, 1)) {
            keep(kind, 1, now);
        }
    }

    /** Writes the counts of the windows that have ended. */
    @Scheduled(fixedDelay = 1, timeUnit = TimeUnit.SECONDS)
    void flushEnded() {
        flush(false);
    }

    @PreDestroy
    void flushAtShutdown() {
        for (int attempt = 0; attempt < SHUTDOWN_ATTEMPTS; attempt++) {
            if (flush(true)) {
                return;
            }
        }
        synchronized (windows) {
            LOG.error("{} denied requests could not be written to the audit log",
                    windows.values().stream().mapToLong(left -> left.unwritten).sum());
        }
    }

    int tracked() {
        synchronized (windows) {
            return windows.size();
        }
    }

    /** @return whether everything selected was written */
    private boolean flush(boolean all) {
        synchronized (flushing) {
            List<Map.Entry<Kind, Window>> due = new ArrayList<>();
            Instant now = clock.instant();
            synchronized (windows) {
                for (Iterator<Map.Entry<Kind, Window>> each = windows.entrySet().iterator(); each.hasNext();) {
                    Map.Entry<Kind, Window> entry = each.next();
                    if (all || ended(entry.getValue(), now)) {
                        if (entry.getValue().unwritten > 0) {
                            due.add(Map.entry(entry.getKey(), entry.getValue()));
                        }
                        each.remove();
                    }
                }
            }
            boolean written = true;
            for (Map.Entry<Kind, Window> entry : due) {
                // After one failure the rest are kept without trying: the log is not reachable.
                written = written && write(entry.getKey(), entry.getValue().unwritten);
                if (!written) {
                    keep(entry.getKey(), entry.getValue().unwritten, entry.getValue().started);
                }
            }
            return written;
        }
    }

    private boolean isFull(Kind kind) {
        synchronized (windows) {
            return !windows.containsKey(kind) && windows.size() >= capacity;
        }
    }

    /** Forgetting a window with nothing left to write loses nothing; otherwise its count is written early. */
    private void makeRoom() {
        synchronized (windows) {
            windows.values().removeIf(idle -> idle.unwritten == 0);
            if (windows.size() < capacity) {
                return;
            }
        }
        flush(true);
    }

    private boolean ended(Window candidate, Instant now) {
        return !now.isBefore(candidate.started.plus(window));
    }

    /** Puts an unwritten count back. New kinds may have filled the table while the write was under way. */
    private void keep(Kind kind, long count, Instant started) {
        synchronized (windows) {
            Kind into = windows.containsKey(kind) || windows.size() < capacity ? kind : combined(kind);
            windows.computeIfAbsent(into, absent -> new Window(started)).unwritten += count;
        }
    }

    /**
     * Counted together, without who or what, but counted. Roles, actions and codes are few, so these
     * entries add only a fixed number beyond the capacity.
     */
    private static Kind combined(Kind kind) {
        return new Kind(new Actor(null, kind.actor().role()), kind.action(), null, null, kind.code());
    }

    private boolean write(Kind kind, long count) {
        try {
            audit.denied(kind.actor(), kind.action(), kind.patientId(), kind.targetId(), kind.code(), count);
            return true;
        } catch (RuntimeException failure) {
            if (failure instanceof AuditUnavailableException unavailable && unavailable.committed()) {
                // The entry is in the log; writing it again would count these denials twice.
                return true;
            }
            LOG.warn("A denied request is not yet in the audit log: {}", failure.getClass().getSimpleName());
            return false;
        }
    }
}
