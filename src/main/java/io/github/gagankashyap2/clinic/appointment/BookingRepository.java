package io.github.gagankashyap2.clinic.appointment;

import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

interface BookingRepository extends JpaRepository<Booking, UUID> {

    /** Makes one patient's booking requests take turns until the transaction ends. */
    @Query(value = "select 1 from pg_advisory_xact_lock(hashtextextended(:patientId, 0))", nativeQuery = true)
    int lockPatient(String patientId);

    @EntityGraph(attributePaths = "slot")
    Optional<Booking> findByPatientIdAndIdempotencyKey(UUID patientId, UUID idempotencyKey);

    @EntityGraph(attributePaths = "slot")
    Optional<Booking> findByIdAndPatientId(UUID id, UUID patientId);

    @EntityGraph(attributePaths = "slot")
    Optional<Booking> findByIdAndSlotDoctorId(UUID id, UUID doctorId);

    /** Share-locked: a cancellation waits, and one already under way is waited for and then seen. */
    @Lock(LockModeType.PESSIMISTIC_READ)
    @Query("""
            select b from Booking b
            where b.id = :id and b.patientId = :patientId and b.status = ACCEPTED
              and b.slot.doctorId = :doctorId and b.slot.startsAt <= :now and b.slot.endsAt >= :endedAfter""")
    Optional<Booking> findForRecordWriting(UUID id, UUID patientId, UUID doctorId, Instant now, Instant endedAfter);

    @EntityGraph(attributePaths = "slot")
    List<Booking> findByPatientIdOrderBySlotStartsAtDescIdAsc(UUID patientId, Pageable page);

    @EntityGraph(attributePaths = "slot")
    List<Booking> findBySlotDoctorIdAndStatusInOrderBySlotStartsAtDescIdAsc(UUID doctorId,
            Collection<Booking.Status> statuses, Pageable page);

    boolean existsBySlotAndStatusIn(Slot slot, Collection<Booking.Status> statuses);

    long countByPatientIdAndStatusInAndSlotEndsAtAfter(UUID patientId, Collection<Booking.Status> statuses,
            Instant now);

    /** Only the caller's own accepted bookings that start within the window. */
    @EntityGraph(attributePaths = "slot")
    @Query("""
            select b from Booking b
            where b.patientId = :patientId and b.status = ACCEPTED
              and b.slot.startsAt > :from and b.slot.startsAt <= :to
            order by b.slot.startsAt, b.id""")
    List<Booking> remindersOfPatient(UUID patientId, Instant from, Instant to);

    @EntityGraph(attributePaths = "slot")
    @Query("""
            select b from Booking b
            where b.slot.doctorId = :doctorId and b.status = ACCEPTED
              and b.slot.startsAt > :from and b.slot.startsAt <= :to
            order by b.slot.startsAt, b.id""")
    List<Booking> remindersOfDoctor(UUID doctorId, Instant from, Instant to);
}
