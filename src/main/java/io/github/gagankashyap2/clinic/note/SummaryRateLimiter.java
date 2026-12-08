package io.github.gagankashyap2.clinic.note;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Sliding windows of 5 requests a minute and 50 a day for each doctor. Kept in memory, so it holds for one
 * instance and starts empty. Memory is bounded: at most 50 times for each of at most 1,000 doctors.
 */
@Component
class SummaryRateLimiter {

    static final int PER_MINUTE = 5;
    static final int PER_DAY = 50;
    static final int MAX_DOCTORS = 1000;

    private final Clock clock;
    private final Map<String, Deque<Instant>> requests = new HashMap<>();

    @Autowired
    SummaryRateLimiter() {
        this(Clock.systemUTC());
    }

    SummaryRateLimiter(Clock clock) {
        this.clock = clock;
    }

    /** Counts the request and returns true, unless the doctor is at a limit. */
    synchronized boolean tryAcquire(String doctor) {
        Instant now = clock.instant();
        Instant dayAgo = now.minus(Duration.ofDays(1));
        if (!requests.containsKey(doctor) && requests.size() >= MAX_DOCTORS) {
            requests.values().removeIf(times -> !times.getLast().isAfter(dayAgo));
            if (requests.size() >= MAX_DOCTORS) {
                return false;
            }
        }
        Deque<Instant> times = requests.computeIfAbsent(doctor, unseen -> new ArrayDeque<>());
        while (!times.isEmpty() && !times.getFirst().isAfter(dayAgo)) {
            times.removeFirst();
        }
        Instant minuteAgo = now.minus(Duration.ofMinutes(1));
        if (times.size() >= PER_DAY || times.stream().filter(time -> time.isAfter(minuteAgo)).count() >= PER_MINUTE) {
            return false;
        }
        times.addLast(now);
        return true;
    }
}
