# Phase 3: Appointments

Gate: concurrency test passes.

## Model
- `slot`: doctor_id, start, end, OPEN/REMOVED. Exclusion constraint (btree_gist) rejects overlapping OPEN ranges per doctor; adjacent allowed.
- `booking`: slot_id, patient_id, status, version, idempotency_key.
- REQUESTED to ACCEPTED, REFUSED (doctor) or CANCELLED (patient); ACCEPTED to CANCELLED. Others: 409.
- Partial unique index: one REQUESTED/ACCEPTED booking per slot. Optimistic lock stops accept/cancel races. Booking share-locks its slot; removal locks it exclusively.
- Keycloak ids only.

## Idempotency and limit
- Booking requires a UUID `Idempotency-Key`, unique per patient, stored on the booking.
- Replay: 201, current booking; different slot: 422. Failures store nothing.
- Booking takes a per-patient advisory transaction lock, then checks key, limit (3), inserts, serialising replays and limit checks.
- Active: REQUESTED/ACCEPTED, slot not ended.

## Endpoints and ownership
- DOCTOR: POST `/api/slots`, DELETE `/api/slots/{id}`, GET `/api/doctor/slots`, GET `/api/doctor/bookings`, POST `/api/bookings/{id}/accept|refuse`
- PATIENT: GET `/api/slots`, POST/GET `/api/bookings`, GET `/api/bookings/{id}`, POST `/api/bookings/{id}/cancel`

Owner ids come from token subject. Others' resources: 404, like missing ones. Admin: 403.

## Acceptance tests
- US-03 own slots: others' removal 404; supplied doctor_id ignored
- US-03 overlap: sequential and concurrent 409
- US-04 concurrency: parallel patients, exactly one 201
- US-04 idempotency: sequential and parallel replay, one row; mismatch 422
- US-04 privacy: others' get/cancel 404, absent from list
- US-04 rebooking: after cancel and refuse
- US-04 limit: fourth 409, including parallel
- US-05 other doctor: accept/refuse 404
- US-05 refused: slot listed and bookable

Also: role matrix, transitions, accept/cancel race.

## Build order
1. Add JPA, Flyway, PostgreSQL driver, Testcontainers (compose image); existing Spring tests get a database
2. Migration, datasource settings
3. Slots, then bookings
4. SecurityConfig, errors without values, size limit
5. Tests, including exact route list; README

## Risks
- Old postgres volume password may break compose; reset needs approval.
- Disabled doctors' slots stay bookable.
- Database user keeps owner rights until Phase 5.
- Accepted: no rate limit; doctors filter out book/cancel churn.

## Out of scope
Notifications, slot editing, recurrence, auditing, edge rate limiting.

## Decisions to approve
- Limit: 3
- Patients may cancel ACCEPTED bookings; doctors cannot revoke acceptance
- Started slots: no create, book, accept, refuse or cancel (409)
- Slots: 15-120 minutes, within 90 days
- Removal is soft; active booking blocks it (409)
- Codes: invalid 400, conflicts/limit 409, key mismatch 422
- Pages: maximum 50; request body: 16 KB
