package io.github.gagankashyap2.clinic.appointment;

import io.github.gagankashyap2.clinic.audit.Actor;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
class BookingController {

    record NewBooking(@NotNull UUID slotId) {
    }

    private final BookingService bookings;

    BookingController(BookingService bookings) {
        this.bookings = bookings;
    }

    @PostMapping("/api/bookings")
    @ResponseStatus(HttpStatus.CREATED)
    BookingService.BookingView book(Authentication patient, @RequestHeader("Idempotency-Key") UUID idempotencyKey,
            @Valid @RequestBody NewBooking booking) {
        return bookings.book(id(patient), booking.slotId(), idempotencyKey);
    }

    @GetMapping("/api/bookings")
    List<BookingService.BookingView> own(Authentication patient, @Valid Paging paging) {
        return bookings.allOfPatient(id(patient), paging.pageable());
    }

    @GetMapping("/api/bookings/{id}")
    BookingService.BookingView one(Authentication patient, @PathVariable UUID id) {
        return bookings.ofPatient(id(patient), id);
    }

    @PostMapping("/api/bookings/{id}/cancel")
    BookingService.BookingView cancel(Authentication patient, @PathVariable UUID id) {
        return bookings.cancel(id(patient), id);
    }

    @GetMapping("/api/doctor/bookings")
    List<BookingService.BookingView> onOwnSlots(Authentication doctor,
            @RequestParam(required = false) Booking.Status status, @Valid Paging paging) {
        Set<Booking.Status> statuses = status == null ? EnumSet.allOf(Booking.Status.class) : EnumSet.of(status);
        return bookings.allOfDoctor(id(doctor), statuses, paging.pageable());
    }

    @PostMapping("/api/bookings/{id}/accept")
    BookingService.BookingView accept(Authentication doctor, @PathVariable UUID id) {
        return bookings.accept(id(doctor), id);
    }

    @PostMapping("/api/bookings/{id}/refuse")
    BookingService.BookingView refuse(Authentication doctor, @PathVariable UUID id) {
        return bookings.refuse(id(doctor), id);
    }

    private static UUID id(Authentication user) {
        return Actor.requireId(user);
    }
}
