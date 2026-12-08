package io.github.gagankashyap2.clinic.note;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

class SummaryRateLimiterTest {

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

    private final TestClock clock = new TestClock();
    private final SummaryRateLimiter limiter = new SummaryRateLimiter(clock);

    @Test
    void allowsFiveInAnyMinute() {
        assertThat(acquire("doctor", 6)).isEqualTo(5);
        clock.advance(Duration.ofSeconds(59));
        assertThat(acquire("doctor", 1)).isZero();
        clock.advance(Duration.ofSeconds(1));
        assertThat(acquire("doctor", 6)).isEqualTo(5);
    }

    @Test
    void allowsFiftyInAnyDay() {
        for (int minute = 0; minute < 10; minute++) {
            assertThat(acquire("doctor", 5)).isEqualTo(5);
            clock.advance(Duration.ofMinutes(1));
        }
        assertThat(acquire("doctor", 1)).isZero();
        assertThat(acquire("other", 1)).isEqualTo(1);

        // The first five leave the window a day after they were made.
        clock.advance(Duration.ofDays(1).minusMinutes(10));
        assertThat(acquire("doctor", 6)).isEqualTo(5);
    }

    @Test
    void tracksABoundedNumberOfDoctors() {
        for (int i = 0; i < SummaryRateLimiter.MAX_DOCTORS; i++) {
            assertThat(limiter.tryAcquire("doctor-" + i)).isTrue();
        }
        assertThat(limiter.tryAcquire("one-more")).isFalse();
        assertThat(limiter.tryAcquire("doctor-0")).isTrue();

        clock.advance(Duration.ofDays(1));
        assertThat(limiter.tryAcquire("one-more")).isTrue();
    }

    private long acquire(String doctor, int attempts) {
        long allowed = 0;
        for (int i = 0; i < attempts; i++) {
            if (limiter.tryAcquire(doctor)) {
                allowed++;
            }
        }
        return allowed;
    }
}
