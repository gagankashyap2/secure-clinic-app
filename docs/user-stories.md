# User stories

Each story becomes one GitHub issue. The phase refers to [PLAN.md](PLAN.md).

## US-01 Sign in with a role (Phase 2)
As a user, I want to sign in once and get only my role's permissions.
- [ ] A request without a valid token gets 401
- [ ] A token with the wrong issuer or audience, or an expired token, gets 401
- [ ] A valid token with the wrong role gets 403
- [ ] Repeated failed logins are temporarily locked out

## US-02 Manage users (Phase 2)
As an admin, I want to create, disable and assign roles to users.
- [ ] Only an admin can do this
- [ ] A disabled user cannot get a new token, and the access token lifetime is short
- [ ] An admin cannot reset an existing user's password, email or MFA, or impersonate them, and has no Keycloak console access
- [ ] A new account gets a random one-time password that must be changed at first sign-in
- [ ] The API's Keycloak service account has only the user-management rights it needs
- [ ] User and role changes are audited once the audit log exists (Phase 5)

## US-03 Publish availability (Phase 3)
As a doctor, I want to publish appointment slots.
- [ ] A doctor can change only their own slots
- [ ] Overlapping slots for one doctor are rejected

## US-04 Book and cancel (Phase 3)
As a patient, I want to book and cancel a slot.
- [ ] Concurrent requests for one slot produce exactly one booking
- [ ] Repeating a request with the same idempotency key creates no second booking
- [ ] A patient cannot see or cancel another patient's booking
- [ ] A cancelled or refused slot can be booked again
- [ ] The number of active bookings per patient is limited

## US-05 Accept or refuse a booking (Phase 3)
As a doctor, I want to accept or refuse bookings on my slots.
- [ ] A doctor cannot act on another doctor's booking
- [ ] A refused slot becomes available again

## US-06 Write notes and prescriptions (Phase 4)
As a doctor, I want to record notes and prescriptions for my patient.
- [ ] Writing requires an accepted appointment with that patient
- [ ] Clinical fields are encrypted in the database
- [ ] Ciphertext moved to another patient or record fails to decrypt
- [ ] No clinical data or personal data appears in logs

## US-07 Rotate encryption keys (Phase 4)
As an operator, I want to rotate the key-encryption key.
- [ ] Old records still decrypt after rotation
- [ ] New records use the new key version

## US-08 Read my records (Phase 4)
As a patient, I want to read my own notes and prescriptions.
- [ ] A patient gets only their own records

## US-09 Control consent (Phase 5)
As a patient, I want to grant and revoke a doctor's access.
- [ ] A doctor without a grant gets 403
- [ ] Revoking takes effect on the next request

## US-10 Audit trail (Phase 5)
As an admin, I want every clinical access recorded and verifiable.
- [ ] Reads, writes, denials, consent changes and role changes are recorded
- [ ] Clinical access fails if the audit entry cannot be written
- [ ] The runtime database user does not own the audit table and can only insert and select on it
- [ ] The chain head is recorded outside the database, and verify compares against it
- [ ] The verify endpoint detects an edited, removed or truncated entry
- [ ] Audit entries contain no clinical data

## US-11 Break-glass read (Phase 5)
As an admin handling an emergency, I want to read a patient's record with a stated reason.
- [ ] The normal clinical endpoints still return 403 to an admin
- [ ] A request without a reason is rejected
- [ ] The access is audited and visible to the patient

## US-12 Encrypted attachments (Phase 6)
As a doctor, I want to attach files to a patient record.
- [ ] Files are encrypted before they reach object storage
- [ ] The same consent rules apply as for notes
- [ ] File size and type are limited

## US-13 Operate the service (Phase 6)
As an operator, I want health and metrics dashboards.
- [ ] Grafana shows live request, error and latency metrics
- [ ] Metrics and management endpoints are not publicly exposed

## US-14 Protected delivery pipeline (Phase 1)
As the maintainer, I want every change checked before it reaches `main`.
- [ ] Build, test, CodeQL and Trivy are required checks, and Dependabot is on
- [ ] Branch protection requires a pull request and also applies to the repo admin
- [ ] The health endpoint works in the non-root container
- [ ] `v0.1.0` is tagged with CI green on `main`

## US-15 Release v1.0.0 (Phase 7)
As a reviewer, I want a verifiable release.
- [ ] Coverage gate of 80% and ZAP scan pass
- [ ] A signed tag, SBOM and GHCR image are published
- [ ] README and setup instructions work from a fresh clone

## US-16 Ship a change (Phase 8)
As the maintainer, I want to deliver the v1.1 change through the normal flow.
- [ ] The change is merged by pull request with CI green
- [ ] Its database migrations are backward compatible with v1.0.0

## US-17 Rollback drill (Phase 9)
As an operator, I want to roll back a bad release.
- [ ] v1.0.0 is restored by image tag within minutes and passes a smoke test
- [ ] The runbook and an incident note are written

## US-18 Release v1.1.0 (Phase 10)
As the maintainer, I want to re-release the fixed change.
- [ ] `v1.1.0` is tagged with a changelog and a green pipeline
