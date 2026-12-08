package io.github.gagankashyap2.clinic.appointment;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AcceptedAppointmentAccess {

    private static final Duration WRITABLE_AFTER_END = Duration.ofHours(24);

    private final BookingRepository bookings;

    AcceptedAppointmentAccess(BookingRepository bookings) {
        this.bookings = bookings;
    }

    /**
     * Whether this doctor may write about this patient for this booking now: it is accepted, and its slot
     * has started and ended at most 24 hours ago. A match is share-locked, so it cannot change before the
     * caller's transaction ends.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean lockForWriting(UUID appointmentId, UUID patientId, UUID doctorId) {
        Instant now = Instant.now();
        return bookings.findForRecordWriting(appointmentId, patientId, doctorId, now, now.minus(WRITABLE_AFTER_END))
                .isPresent();
    }
}
