package io.github.gagankashyap2.clinic.appointment;

import java.util.UUID;
import org.springframework.stereotype.Service;

@Service
public class AcceptedAppointmentAccess {

    private final BookingRepository bookings;

    AcceptedAppointmentAccess(BookingRepository bookings) {
        this.bookings = bookings;
    }

    public boolean matches(UUID appointmentId, UUID patientId, UUID doctorId) {
        return bookings.existsByIdAndPatientIdAndSlotDoctorIdAndStatus(
                appointmentId, patientId, doctorId, Booking.Status.ACCEPTED);
    }
}
