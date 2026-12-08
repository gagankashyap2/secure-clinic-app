package io.github.gagankashyap2.clinic.record;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
class ClinicalRecordRotationController {

    record BatchResult(int rotated) {
    }

    private final ClinicalRecordRotationService rotation;

    ClinicalRecordRotationController(ClinicalRecordRotationService rotation) {
        this.rotation = rotation;
    }

    @PostMapping("/api/admin/clinical-records/rotate")
    @ResponseStatus(HttpStatus.OK)
    BatchResult rotateNextBatch() {
        return new BatchResult(rotation.rotateNextBatch());
    }
}
