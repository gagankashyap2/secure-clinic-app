# Runbook: roll back to a previous release

Stub, written in Phase 7 and completed in the Phase 9 drill.

## Principle
Images are immutable and versioned on GHCR. Roll back by redeploying the previous release **by digest**,
not by a tag. The database schema stays as it is: migrations are backward compatible (expand/contract),
so the older app runs on the newer schema. Fix forward; never undo a migration.

## Steps
1. Find the digest of the version to return to in its GitHub release notes (or `release.yml` run log).
2. Verify it, as in [SECURITY.md](../../SECURITY.md#verify-a-release).
3. Back up the database and keep every clinical key version (see the README).
4. Deploy the image `ghcr.io/gagankashyap2/secure-clinic-app@sha256:<digest>`.
5. Smoke test: `GET /healthz` answers 200, and a demo patient can sign in and list bookings.
6. Record what happened and why.

## Open items for Phase 9
- The exact compose override for pinning the app image by digest.
- Time taken and the incident note.
