# Changelog

Release notes for each version. The release workflow copies the section of the tagged version into
the GitHub release, so every release needs one.

## [1.1.0]

### Added
- Appointment reminders: `GET /api/reminders?hours=` lists the caller's own accepted appointments that
  start within 24 hours (at most 72) as id, start and end. Patients and doctors only; computed on
  request, nothing is sent.
- Audit export: `GET /api/admin/audit/export?from=&to=` gives an admin the audit log as CSV, with
  previous hash and hash so the chain can be rechecked offline. At most 31 days and 5000 entries
  (otherwise 422). Each export is itself an `AUDIT_EXPORT` entry, written before any data is sent; if it
  cannot be written the answer is 503 with no data. Never exported: clinical text, reasons, names or
  request paths. Cells that could run as spreadsheet formulas get a leading `'`.

### Docs
- One rollback runbook: the stale stub `docs/runbooks/rollback.md` is removed and every link points to
  [docs/runbook-rollback.md](docs/runbook-rollback.md).
- Upgrade notes from 1.0.0 in the README.

### Database
- No migration. The schema is unchanged and v1.0.0 runs against it.

## [1.0.0]

First release. All data is synthetic; the app is not for real patients.

### Added
- Sign-in with Keycloak and deny-by-default role rules for patients, doctors and admins.
- Admin user management through the API.
- Appointment slots and bookings, with no double booking and idempotent requests.
- Encrypted notes, prescriptions and attached files (AES-256-GCM envelope encryption) with key rotation.
- Patient-controlled consent, and audited emergency (break-glass) access for admins.
- A hash-chained audit log with a verify endpoint.
- Prometheus metrics and a Grafana dashboard.
- Test coverage gate: the build fails below 80% line coverage.
- ZAP baseline scan of the unauthenticated surface in CI.
- Release pipeline: signed annotated tag, image on GitHub Container Registry, CycloneDX SBOM, and
  keyless cosign signature and SBOM attestation.

### Known limits
See the accepted risks in the [threat model](docs/threat-model.md).

### Verify this release
See [SECURITY.md](SECURITY.md). The image is `ghcr.io/gagankashyap2/secure-clinic-app:1.0.0`; there is
no `latest` tag. Use the digest printed in the release notes.
