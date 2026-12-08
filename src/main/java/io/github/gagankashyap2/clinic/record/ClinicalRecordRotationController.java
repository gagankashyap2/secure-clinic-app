package io.github.gagankashyap2.clinic.record;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
class ClinicalRecordRotationController {

    private final ClinicalRecordRotationService rotation;

    ClinicalRecordRotationController(ClinicalRecordRotationService rotation) {
        this.rotation = rotation;
    }

    /** Answers counts only: no record or patient reaches the admin. */
    @PostMapping("/api/admin/clinical-records/rotate")
    ClinicalRecordRotationService.Result rotate() {
        return rotation.rotate();
    }
}
