package io.github.gagankashyap2.clinic.record;

import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class ClinicalRecordRotationService {

    private static final int BATCH_SIZE = 100;

    private final NoteRepository notes;
    private final PrescriptionRepository prescriptions;
    private final ClinicalRecordCrypto crypto;

    ClinicalRecordRotationService(NoteRepository notes, PrescriptionRepository prescriptions,
            ClinicalRecordCrypto crypto) {
        this.notes = notes;
        this.prescriptions = prescriptions;
        this.crypto = crypto;
    }

    @Transactional
    int rotateNextBatch() {
        int rotated = 0;
        var noteBatch = notes.findByKeyVersionLessThan(
                crypto.activeVersion(), PageRequest.of(0, BATCH_SIZE, Sort.by("id")));
        for (Note note : noteBatch) {
            note.replaceEnvelope(crypto.rotate(note.getId(), note.getPatientId(), note.envelope()));
            rotated++;
        }
        int remaining = BATCH_SIZE - rotated;
        if (remaining > 0) {
            var prescriptionBatch = prescriptions.findByKeyVersionLessThan(
                    crypto.activeVersion(), PageRequest.of(0, remaining, Sort.by("id")));
            for (Prescription prescription : prescriptionBatch) {
                prescription.replaceEnvelope(
                        crypto.rotate(prescription.getId(), prescription.getPatientId(), prescription.envelope()));
                rotated++;
            }
        }
        return rotated;
    }

}
