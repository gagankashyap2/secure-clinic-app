package io.github.gagankashyap2.clinic.record;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

interface AttachmentRepository extends JpaRepository<Attachment, UUID> {

    Optional<Attachment> findByDoctorIdAndIdempotencyKey(UUID doctorId, UUID idempotencyKey);

    Optional<Attachment> findByIdAndPatientId(UUID id, UUID patientId);

    List<Attachment> findByPatientIdOrderByCreatedAtDescIdAsc(UUID patientId, Pageable page);
}
