# Phase 5: Consent and audit

Gate: admin/ungranted doctor 403; tampering detected.

## Consent
- Patient: `PUT|DELETE /api/consents/{doctorId}`, `GET /api/consents`.
- New: `GET /api/doctor/patients/{patientId}/notes[/{id}]`, same for prescriptions.
- Only doctor reads need consent. Order: role 403, consent 403 (share-locked), record 404. Writes stay booking-gated (404).

## Database roles
- One-shot `migrate` service (app image, owner `POSTGRES_USER`) creates/updates `clinic_runtime`, runs Flyway. App gets only runtime password (`DB_RUNTIME_PASSWORD`, setup-generated).
- Runtime: `audit_log` SELECT/INSERT only; least privilege elsewhere. Startup rejects owner, superuser or wider rights.
- Existing volumes upgrade without reset.
- Testcontainers: owner migrates; app uses runtime.

## Audit chain
- Record reads/writes, rotation, denials, consent and user changes. Access shares the entry's transaction.
- Entry: sequence, microsecond time, actor, role, action, outcome, patient/target ids, correlation id, code/digest, previous hash. SHA-256 over versioned, length-prefixed fields; null distinct.
- Flush, then take two-integer advisory lock last (no clash with existing locks). Timeout: 503.
- Head file on its own volume. Commit, atomically advance (file-locked, never backwards), then respond. Failure: 503.
- DB ahead is normal. Append and verify require the head's row/hash, so truncation stays detectable.
- Missing head with entries: refuse; manual re-anchor. Host/app access can forge it.
- `GET /api/admin/audit/verify` reads head, rechecks whole chain.
- Denials: written after rollback; role 403s in Security's access-denied handler. No raw paths.
- User/role changes: anchor intent before Keycloak, outcome after. Missing outcome means unknown.

## Break-glass
`POST /api/admin/patients/{id}/break-glass` with reason. Reason is encrypted outside chain (rotated, key-checked); entry holds ciphertext digest. Patient: `GET /api/break-glass`.

## Cleanups
ADR 0002: Accepted. Limits count decoded code points; record POSTs allow 64 KB.

## Tests
|Checkbox|Test|Removed control|
|-|-|-|
|09 ungranted|403|consent check|
|09 revoke|next read 403|revoke deletion|
|10 recorded|every event type|each append|
|10 fail closed|insert/head failure: no data|shared transaction/anchor|
|10 privileges|runtime UPDATE/DELETE/ALTER fail|grants/ownership|
|10 head|crash gap passes; truncate then append fails|head comparison|
|10 verify|edit, remove, truncate|hash, sequence, head|
|10 no clinical|marker text absent|reason encryption/path exclusion|
|11 admin|normal routes 403|role rules|
|11 reason|blank rejected|validation|
|11 visible|entry and patient listing|append/listing|

Also: concurrency; maximum escaped note.

## Approved decisions
1. Consent for writes? No.
2. Reason? Encrypted free text, 10–500.
3. Separate migrator? Yes.
4. File head, single instance? Yes.
5. Missing head? Manual re-anchor.
6. Record every denial; repeats of the same denial within one minute are written as one summary entry with a count.
7. Limit unit? Code points.
8. Consent scope? All records, no expiry/doctor-ID check.
