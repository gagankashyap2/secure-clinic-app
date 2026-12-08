package io.github.gagankashyap2.clinic.appointment;

import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

interface SlotRepository extends JpaRepository<Slot, UUID> {

    /** Held until the transaction ends. The seed keeps this apart from the per-patient booking lock. */
    @Query(value = "select 1 from pg_advisory_xact_lock(hashtextextended(:doctorId, 1))", nativeQuery = true)
    int lockPublishing(String doctorId);

    /** Held by a booking: bookings run side by side, but the slot cannot be removed meanwhile. */
    @Lock(LockModeType.PESSIMISTIC_READ)
    @Query("select s from Slot s where s.id = :id")
    Optional<Slot> findForBooking(UUID id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from Slot s where s.id = :id and s.doctorId = :doctorId")
    Optional<Slot> findForRemoval(UUID id, UUID doctorId);

    @Query("""
            select s from Slot s
            where s.status = OPEN and s.startsAt > :now
              and not exists (select b from Booking b where b.slot = s and b.status in (REQUESTED, ACCEPTED))
            order by s.startsAt, s.id""")
    List<Slot> findAvailable(Instant now, Pageable page);

    @Query("""
            select s from Slot s
            where s.doctorId = :doctorId and s.status = OPEN and s.endsAt > :now
            order by s.startsAt, s.id""")
    List<Slot> findUpcoming(UUID doctorId, Instant now, Pageable page);
}
