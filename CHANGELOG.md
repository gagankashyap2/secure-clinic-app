# Changelog

Release notes for each version. The release workflow copies the section of the tagged version into
the GitHub release, so every release needs one.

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
