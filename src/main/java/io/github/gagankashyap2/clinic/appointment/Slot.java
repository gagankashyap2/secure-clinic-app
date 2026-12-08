package io.github.gagankashyap2.clinic.appointment;

import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import java.time.Instant;
import java.util.UUID;
import org.hibernate.annotations.DynamicUpdate;

/** A period a doctor offers. Removal only changes the status, so bookings keep their slot. */
@Entity
// The database role may update only the columns that change.
@DynamicUpdate
class Slot {

    enum Status {
        OPEN,
        REMOVED
    }

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;
    private UUID doctorId;
    private Instant startsAt;
    private Instant endsAt;
    @Enumerated(EnumType.STRING)
    private Status status;

    protected Slot() {
    }

    Slot(UUID doctorId, Instant startsAt, Instant endsAt) {
        this.doctorId = doctorId;
        this.startsAt = startsAt;
        this.endsAt = endsAt;
        this.status = Status.OPEN;
    }

    UUID getId() {
        return id;
    }

    UUID getDoctorId() {
        return doctorId;
    }

    Instant getStartsAt() {
        return startsAt;
    }

    Instant getEndsAt() {
        return endsAt;
    }

    boolean isOpen() {
        return status == Status.OPEN;
    }

    boolean hasStarted() {
        return !startsAt.isAfter(Instant.now());
    }

    void remove() {
        status = Status.REMOVED;
    }
}
