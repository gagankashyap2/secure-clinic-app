package io.github.gagankashyap2.clinic.appointment;

import io.github.gagankashyap2.clinic.audit.AuditAction;
import io.github.gagankashyap2.clinic.audit.AuditedRefusal;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
class SlotService {

    private static final Duration SHORTEST = Duration.ofMinutes(15);
    private static final Duration LONGEST = Duration.ofMinutes(120);
    private static final Duration FURTHEST_AHEAD = Duration.ofDays(90);

    record SlotView(UUID id, UUID doctorId, Instant start, Instant end) {

        static SlotView of(Slot slot) {
            return new SlotView(slot.getId(), slot.getDoctorId(), slot.getStartsAt(), slot.getEndsAt());
        }
    }

    private final SlotRepository slots;
    private final BookingRepository bookings;

    SlotService(SlotRepository slots, BookingRepository bookings) {
        this.slots = slots;
        this.bookings = bookings;
    }

    /**
     * The database rejects a slot that overlaps another open one of the same doctor. Publishing is
     * serialised per doctor because parallel overlapping inserts otherwise deadlock on that constraint.
     */
    @Transactional
    SlotView publish(UUID doctorId, Instant start, Instant end) {
        // The database keeps microseconds.
        Instant from = start.truncatedTo(ChronoUnit.MICROS);
        Instant to = end.truncatedTo(ChronoUnit.MICROS);
        Instant now = Instant.now();
        Duration length = Duration.between(from, to);
        if (length.compareTo(SHORTEST) < 0 || length.compareTo(LONGEST) > 0
                || from.isAfter(now.plus(FURTHEST_AHEAD))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Slot length or date is out of range");
        }
        if (!from.isAfter(now)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Slot has already started");
        }
        slots.lockPublishing(doctorId.toString());
        return SlotView.of(slots.saveAndFlush(new Slot(doctorId, from, to)));
    }

    @Transactional
    void remove(UUID doctorId, UUID slotId) {
        Slot slot = slots.findForRemoval(slotId, doctorId)
                .orElseThrow(() -> new AuditedRefusal(HttpStatus.NOT_FOUND, "No such slot",
                        AuditAction.SLOT_REMOVE, null, slotId, "NO_SLOT"));
        // The doctor's own, already removed: the same answer, but nothing was denied.
        if (!slot.isOpen()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No such slot");
        }
        if (slot.hasStarted()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Slot has already started");
        }
        if (bookings.existsBySlotAndStatusIn(slot, Booking.Status.ACTIVE)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Slot has an active booking");
        }
        slot.remove();
    }

    List<SlotView> available(Pageable page) {
        return slots.findAvailable(Instant.now(), page).stream().map(SlotView::of).toList();
    }

    List<SlotView> upcoming(UUID doctorId, Pageable page) {
        return slots.findUpcoming(doctorId, Instant.now(), page).stream().map(SlotView::of).toList();
    }
}
