# Phase 4: encrypted clinical records (US-06–US-08)

The encryption scope in `docs/PLAN.md` is separate from PR #30's note summarizer.

## Storage and encryption

- `notes` and `prescriptions` store record, patient, doctor and accepted appointment IDs; timestamps; KEK version; wrapped per-record DEK; and per-field nonce/ciphertext. Never persist clinical plaintext.
- Use a random 256-bit DEK per record; encrypt each clinical field separately with AES-256-GCM and a unique nonce. Wrap the DEK with an environment-sourced, versioned KEK; never log keys.
- AAD includes record ID, patient ID, KEK version and field name. Any change or move must fail authentication. Never log clinical or personal data, including on request or crypto failures.

## Access and rotation

- Only a doctor on an accepted appointment matching that doctor and patient may write. Patients may only read their own records, never mutate; another patient's ID returns 404.
- Rotation: activate a higher KEK version; new records use it. Repeatedly call admin-only `POST /api/admin/clinical-records/rotate` until it reports zero records, then verify records and a backup restore. The bounded batch unwraps old DEKs, re-encrypts fields with fresh nonces/new AAD, and rewraps the DEKs. Retain old KEKs until verification and approval.

## Checkbox-to-test map

| Story checkbox | Test |
|---|---|
| US-06: accepted appointment required | `ClinicalRecordsTest.writesRequireAnAcceptedAppointmentMatchingTheDoctorAndPatient` |
| US-06: fields encrypted in database | `ClinicalRecordsTest.acceptedAppointmentWritesEncryptedNoteAndPrescriptionVisibleOnlyToTheirPatient` |
| US-06: moved ciphertext fails | `ClinicalRecordCryptoTest.encryptsFieldsSeparatelyAndRejectsChangedAuthenticatedContext`; `ClinicalRecordsTest.tamperedRecordContextFailsClosed` |
| US-06: no sensitive data in logs | `ClinicalRecordsTest.clinicalAndPersonalDataNeverAppearInLogs` |
| US-07: old records decrypt after rotation | `ClinicalRecordsTest.oldRecordsRemainReadableAfterResumableBatchRotation`; `ClinicalRecordCryptoTest.oldRecordsDecryptAndRotateToTheActiveVersion` |
| US-07: new records use new version | `ClinicalRecordsTest.oldRecordsRemainReadableAfterResumableBatchRotation` |
| US-08: patient gets only own records | `ClinicalRecordsTest.acceptedAppointmentWritesEncryptedNoteAndPrescriptionVisibleOnlyToTheirPatient`; `ClinicalRecordsTest.patientsCannotWriteOrMutateRecords` |

## Decisions to approve

1. Encrypt note content and prescription medication, dose, and instructions; retain lookup IDs and timestamps as relational metadata.
2. Use `CLINICAL_KEK_KEYS_JSON` (version-to-Base64 map) and keep old keys until rotation and backup-restore verification.
3. Use admin-only 100-record rotation batches; repeat until zero, then remove old keys only after approval.
