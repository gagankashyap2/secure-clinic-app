package io.github.gagankashyap2.clinic.record;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

interface NoteRepository extends JpaRepository<Note, UUID> {

    /**
     * Makes one doctor's record writes, notes and prescriptions alike, take turns until the transaction
     * ends. The seed keeps this apart from the booking and slot locks.
     */
    @Query(value = "select 1 from pg_advisory_xact_lock(hashtextextended(:doctorId, 2))", nativeQuery = true)
    int lockDoctor(String doctorId);

    Optional<Note> findByDoctorIdAndIdempotencyKey(UUID doctorId, UUID idempotencyKey);

    Optional<Note> findByIdAndPatientId(UUID id, UUID patientId);

    List<Note> findByPatientIdOrderByCreatedAtDescIdAsc(UUID patientId, Pageable page);
}
