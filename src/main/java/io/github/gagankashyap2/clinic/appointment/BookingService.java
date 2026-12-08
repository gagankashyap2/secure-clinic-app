package io.github.gagankashyap2.clinic.appointment;

import io.github.gagankashyap2.clinic.audit.AuditAction;
import io.github.gagankashyap2.clinic.audit.AuditedRefusal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/** Every lookup includes the caller's id, so someone else's booking is the same as a missing one. */
@Service
class BookingService {

    private static final int MAX_ACTIVE_BOOKINGS = 3;

    record BookingView(UUID id, UUID slotId, UUID doctorId, UUID patientId, Instant start, Instant end,
            Booking.Status status) {

        static BookingView of(Booking booking) {
            Slot slot = booking.getSlot();
            return new BookingView(booking.getId(), slot.getId(), slot.getDoctorId(), booking.getPatientId(),
                    slot.getStartsAt(), slot.getEndsAt(), booking.getStatus());
        }
    }

    private final SlotRepository slots;
    private final BookingRepository bookings;

    BookingService(SlotRepository slots, BookingRepository bookings) {
        this.slots = slots;
        this.bookings = bookings;
    }

    /**
     * Repeating a successful request returns its booking. The patient lock makes repeats and the limit
     * check take turns; the database rejects a second active booking of a slot.
     */
    @Transactional
    BookingView book(UUID patientId, UUID slotId, UUID idempotencyKey) {
        bookings.lockPatient(patientId.toString());
        Optional<Booking> earlier = bookings.findByPatientIdAndIdempotencyKey(patientId, idempotencyKey);
        if (earlier.isPresent()) {
            if (!earlier.get().getSlot().getId().equals(slotId)) {
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT,
                        "Idempotency key was used for another slot");
            }
            return BookingView.of(earlier.get());
        }
        Slot slot = slots.findForBooking(slotId)
                .filter(Slot::isOpen)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No such slot"));
        requireNotStarted(slot);
        if (bookings.countByPatientIdAndStatusInAndSlotEndsAtAfter(patientId, Booking.Status.ACTIVE, Instant.now())
                >= MAX_ACTIVE_BOOKINGS) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Active booking limit reached");
        }
        return BookingView.of(bookings.saveAndFlush(new Booking(slot, patientId, idempotencyKey)));
    }

    BookingView ofPatient(UUID patientId, UUID bookingId) {
        return BookingView.of(found(bookings.findByIdAndPatientId(bookingId, patientId),
                AuditAction.BOOKING_READ, bookingId));
    }

    List<BookingView> allOfPatient(UUID patientId, Pageable page) {
        return bookings.findByPatientIdOrderBySlotStartsAtDescIdAsc(patientId, page).stream()
                .map(BookingView::of)
                .toList();
    }

    List<BookingView> allOfDoctor(UUID doctorId, Set<Booking.Status> statuses, Pageable page) {
        return bookings.findBySlotDoctorIdAndStatusInOrderBySlotStartsAtDescIdAsc(doctorId, statuses, page).stream()
                .map(BookingView::of)
                .toList();
    }

    @Transactional
    BookingView cancel(UUID patientId, UUID bookingId) {
        return change(found(bookings.findByIdAndPatientId(bookingId, patientId), AuditAction.BOOKING_CANCEL,
                bookingId), Booking.Status.CANCELLED);
    }

    @Transactional
    BookingView accept(UUID doctorId, UUID bookingId) {
        return change(found(bookings.findByIdAndSlotDoctorId(bookingId, doctorId), AuditAction.BOOKING_ACCEPT,
                bookingId), Booking.Status.ACCEPTED);
    }

    @Transactional
    BookingView refuse(UUID doctorId, UUID bookingId) {
        return change(found(bookings.findByIdAndSlotDoctorId(bookingId, doctorId), AuditAction.BOOKING_REFUSE,
                bookingId), Booking.Status.REFUSED);
    }

    /** The version column makes the slower of two simultaneous changes fail at commit. */
    private BookingView change(Booking booking, Booking.Status next) {
        requireNotStarted(booking.getSlot());
        if (!booking.getStatus().canBecome(next)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Booking cannot change to this status");
        }
        booking.setStatus(next);
        return BookingView.of(booking);
    }

    private static Booking found(Optional<Booking> booking, AuditAction attempted, UUID bookingId) {
        return booking.orElseThrow(() -> new AuditedRefusal(HttpStatus.NOT_FOUND, "No such booking", attempted,
                null, bookingId, "NO_BOOKING"));
    }

    private static void requireNotStarted(Slot slot) {
        if (slot.hasStarted()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Slot has already started");
        }
    }
}
