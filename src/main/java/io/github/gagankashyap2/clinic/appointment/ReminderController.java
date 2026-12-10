package io.github.gagankashyap2.clinic.appointment;

import io.github.gagankashyap2.clinic.audit.Actor;
import io.github.gagankashyap2.clinic.user.Role;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * Reminders are computed when asked for: the caller's own accepted appointments that start soon. The
 * caller comes from the token, and only the booking id and its times are answered.
 */
@RestController
class ReminderController {

    static final int DEFAULT_HOURS = 24;
    static final int MAX_HOURS = 72;

    record Reminder(UUID id, Instant start, Instant end) {

        static Reminder of(Booking booking) {
            return new Reminder(booking.getId(), booking.getSlot().getStartsAt(), booking.getSlot().getEndsAt());
        }
    }

    private final BookingRepository bookings;

    ReminderController(BookingRepository bookings) {
        this.bookings = bookings;
    }

    @GetMapping("/api/reminders")
    List<Reminder> upcoming(Authentication caller, @RequestParam(defaultValue = "24") int hours) {
        if (hours < 1 || hours > MAX_HOURS) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid request");
        }
        UUID id = Actor.requireId(caller);
        Instant from = Instant.now();
        Instant to = from.plus(Duration.ofHours(hours));
        boolean doctor = caller.getAuthorities().stream()
                .anyMatch(role -> role.getAuthority().equals("ROLE_" + Role.DOCTOR.name()));
        return (doctor ? bookings.remindersOfDoctor(id, from, to) : bookings.remindersOfPatient(id, from, to))
                .stream()
                .map(Reminder::of)
                .toList();
    }
}
