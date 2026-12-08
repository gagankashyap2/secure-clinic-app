package io.github.gagankashyap2.clinic.record;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

interface NoteRepository extends JpaRepository<Note, UUID> {

    Optional<Note> findByIdAndPatientId(UUID id, UUID patientId);

    List<Note> findByPatientIdOrderByCreatedAtDescIdAsc(UUID patientId, Pageable page);

    List<Note> findByKeyVersionLessThan(int version, Pageable page);
}
