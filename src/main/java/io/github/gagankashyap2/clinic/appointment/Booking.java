package io.github.gagankashyap2.clinic.appointment;

import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Version;
import java.util.Set;
import java.util.UUID;
import org.hibernate.annotations.DynamicUpdate;

@Entity
// The database role may update only the columns that change.
@DynamicUpdate
class Booking {

    enum Status {
        REQUESTED,
        ACCEPTED,
        REFUSED,
        CANCELLED;

        /** The statuses that occupy a slot; the partial unique index lists the same two. */
        static final Set<Status> ACTIVE = Set.of(REQUESTED, ACCEPTED);

        boolean canBecome(Status next) {
            return switch (this) {
                case REQUESTED -> next != REQUESTED;
                case ACCEPTED -> next == CANCELLED;
                case REFUSED, CANCELLED -> false;
            };
        }
    }

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    private Slot slot;
    private UUID patientId;
    @Enumerated(EnumType.STRING)
    private Status status;
    @Version
    private long version;
    private UUID idempotencyKey;

    protected Booking() {
    }

    Booking(Slot slot, UUID patientId, UUID idempotencyKey) {
        this.slot = slot;
        this.patientId = patientId;
        this.idempotencyKey = idempotencyKey;
        this.status = Status.REQUESTED;
    }

    UUID getId() {
        return id;
    }

    Slot getSlot() {
        return slot;
    }

    UUID getPatientId() {
        return patientId;
    }

    Status getStatus() {
        return status;
    }

    void setStatus(Status status) {
        this.status = status;
    }
}
