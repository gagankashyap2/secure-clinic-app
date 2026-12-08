package io.github.gagankashyap2.clinic.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Every denial is counted exactly once, however it is grouped. */
class DenialRecorderTest {

    private record Written(UUID patient, String code, long count) {
    }

    private static final class TestClock extends Clock {

        private Instant now = Instant.parse("2030-01-01T00:00:00Z");

        void advance(Duration time) {
            now = now.plus(time);
        }

        @Override
        public Instant instant() {
            return now;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }

    private final AuditLog audit = mock(AuditLog.class);
    private final TestClock clock = new TestClock();
    private final List<Written> written = new ArrayList<>();
    private final UUID patient = UUID.randomUUID();
    private boolean logAvailable = true;
    private DenialRecorder denials;

    @BeforeEach
    void recorder() {
        recordWrites();
        denials = new DenialRecorder(audit, Duration.ofMinutes(1), clock, 3);
    }

    private void recordWrites() {
        doAnswer(call -> {
            if (!logAvailable) {
                throw new IllegalStateException("unavailable");
            }
            synchronized (written) {
                written.add(new Written(call.getArgument(2), call.getArgument(4), call.getArgument(5)));
            }
            return null;
        }).when(audit).denied(any(), any(), any(), any(), any(), anyLong());
    }

    @Test
    void theFirstIsWrittenAtOnceAndTheRestAsOneCountWhenTheMinuteEnds() {
        deny(patient, 5);
        assertThat(written).containsExactly(new Written(patient, "ROLE", 1));

        clock.advance(Duration.ofSeconds(59));
        denials.flushEnded();
        assertThat(written).hasSize(1);

        clock.advance(Duration.ofSeconds(1));
        denials.flushEnded();
        assertThat(written).containsExactly(new Written(patient, "ROLE", 1), new Written(patient, "ROLE", 4));
        denials.flushEnded();
        assertThat(written).hasSize(2);
        assertThat(denials.tracked()).isZero();
    }

    @Test
    void differentDenialsAreNotGrouped() {
        UUID other = UUID.randomUUID();
        deny(patient, 1);
        deny(other, 1);
        denials.record(AuditAction.NOTE_READ, patient, null, "NO_CONSENT");

        assertThat(written).containsExactly(new Written(patient, "ROLE", 1), new Written(other, "ROLE", 1),
                new Written(patient, "NO_CONSENT", 1));
    }

    @Test
    void aCountNotYetFlushedIsWrittenBeforeANewMinuteStarts() {
        deny(patient, 3);
        clock.advance(Duration.ofMinutes(2));

        deny(patient, 1);

        assertThat(written).extracting(Written::count).containsExactly(1L, 2L, 1L);
    }

    @Test
    void failedWritesAreRetriedUntilTheyAreIn() {
        logAvailable = false;
        deny(patient, 3);
        clock.advance(Duration.ofMinutes(1));
        denials.flushEnded();
        denials.flushEnded();
        assertThat(written).isEmpty();

        logAvailable = true;
        denials.flushEnded();

        assertThat(written).containsExactly(new Written(patient, "ROLE", 3));
    }

    @Test
    void shutdownWritesWhatHasNotYetBeenWritten() {
        deny(patient, 4);

        denials.flushAtShutdown();

        assertThat(written).extracting(Written::count).containsExactly(1L, 3L);
    }

    @Test
    void aFullTableIsFlushedEarlyAndStaysBounded() {
        List<UUID> patients = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            patients.add(UUID.randomUUID());
            deny(patients.get(i), 2);
            assertThat(denials.tracked()).isLessThanOrEqualTo(3);
        }
        denials.flushAtShutdown();

        for (UUID each : patients) {
            assertThat(written).filteredOn(entry -> each.equals(entry.patient()))
                    .extracting(Written::count).containsExactly(1L, 1L);
        }
    }

    /** With nothing writable, further kinds are counted together: bounded, and nothing dropped. */
    @Test
    void memoryStaysBoundedWhileNothingCanBeWritten() {
        logAvailable = false;
        for (int i = 0; i < 500; i++) {
            deny(UUID.randomUUID(), 1);
        }
        assertThat(denials.tracked()).isEqualTo(4);

        logAvailable = true;
        clock.advance(Duration.ofMinutes(1));
        denials.flushEnded();

        assertThat(written).extracting(Written::count).containsExactlyInAnyOrder(1L, 1L, 1L, 497L);
    }

    /** Counts put back after a stalled write must not push the table past its limit. */
    @Test
    void theBoundHoldsWhenOtherKindsArriveDuringAFailingWrite() {
        List<UUID> early = List.of(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        early.forEach(each -> deny(each, 2));
        AtomicBoolean arrived = new AtomicBoolean();
        doAnswer(call -> {
            if (arrived.compareAndSet(false, true)) {
                // While this write is under way, three other kinds fill the table.
                for (int i = 0; i < 3; i++) {
                    deny(UUID.randomUUID(), 1);
                }
            }
            throw new IllegalStateException("unavailable");
        }).when(audit).denied(any(), any(), any(), any(), any(), anyLong());
        clock.advance(Duration.ofMinutes(1));

        denials.flushEnded();

        // The three new kinds, and one that combines the three put back.
        assertThat(denials.tracked()).isEqualTo(4);
        recordWrites();
        denials.flushAtShutdown();
        assertThat(written.stream().mapToLong(Written::count).sum()).isEqualTo(3 + 3 + 3);
        assertThat(written).extracting(Written::count).containsExactlyInAnyOrder(1L, 1L, 1L, 1L, 1L, 1L, 3L);
    }

    @Test
    void concurrentDenialsAreAllCounted() {
        try (ExecutorService executor = Executors.newFixedThreadPool(8)) {
            for (int i = 0; i < 400; i++) {
                int turn = i;
                executor.submit(() -> {
                    deny(patient, 1);
                    if (turn % 50 == 0) {
                        denials.flushAtShutdown();
                    }
                });
            }
        }
        denials.flushAtShutdown();

        assertThat(written.stream().mapToLong(Written::count).sum()).isEqualTo(400);
    }

    private void deny(UUID about, int times) {
        for (int i = 0; i < times; i++) {
            denials.record(AuditAction.NOTE_READ, about, null, "ROLE");
        }
    }
}
