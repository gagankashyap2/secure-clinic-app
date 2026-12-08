package io.github.gagankashyap2.clinic.record;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

interface PrescriptionRepository extends JpaRepository<Prescription, UUID> {

    Optional<Prescription> findByDoctorIdAndIdempotencyKey(UUID doctorId, UUID idempotencyKey);

    Optional<Prescription> findByIdAndPatientId(UUID id, UUID patientId);

    List<Prescription> findByPatientIdOrderByCreatedAtDescIdAsc(UUID patientId, Pageable page);
}
