# Phase 10 plan: release v1.1.0 (US-18)

## Purpose
Ship the Phase 7 and 8 features (reminders, audit export) as v1.1.0. The drill found no code defect, so there is no code fix. The flaky Windows `AuditChainTest` 503 is pre-existing and stays unfixed.

## Fixes (docs and test only)
1. Delete the stale stub `docs/runbooks/rollback.md`, which duplicates `docs/runbook-rollback.md`.
2. Repoint README (line 480) and `docs/PLAN.md` (line 39) to `docs/runbook-rollback.md`.
3. `ReleaseControlsTest` pins the stub path; repoint it, keeping "by digest", `@sha256:`, `/healthz`.

## Changelog
Rename the Unreleased heading to `## [1.1.0]`. release.yml matches that exact line, so a date suffix would fail the release. The date is the tag date: leave it out in the PR and never guess it. Add a Docs entry for the runbook consolidation. Keep "no migration". Assert `[1.1.0]` in the test.

## Version
`pom.xml` project version 1.0.0 to 1.1.0 only, as #36. Leave the parent 4.2.0.

## Consistency
- SECURITY.md: supported line becomes v1.1.x and `main`; example becomes `git tag -v v1.1.0`. The test pins `v1.0.x`, so update it.
- README: version sentence becomes 1.1.0, plus upgrade notes.
- Grep for `1.0.0` and `v1.0`; keep only historical mentions.

## Upgrade from 1.0.0
Schema unchanged, no migration, no new variables. Pull the image by digest from the release notes, then `docker compose pull` and `up -d` (or `up -d --build`). Smoke test `/healthz` and patient bookings. Rollback to 1.0.0 by digest still works (drill: 22 s); it was never tested on a newer schema, and 1.1.0 adds none.

## Release checks
- `.\mvnw.cmd verify` green, including CoverageGate (80%) and ReleaseControlsTest.
- Green on the merge commit: "Build, test, and scan image", "ZAP baseline scan", "CodeQL analysis".
- release.yml refuses: bad tag format, unsigned or lightweight tag, commit off main, missing checks, missing changelog section, existing image tag.
- After release, do what the drill skipped: `git tag -v v1.1.0`, `cosign verify`, `cosign verify-attestation --type cyclonedx` (SECURITY.md), and confirm the SBOM.

## Maintainer steps after merge
Say GO; pull main and confirm CI; create and push signed annotated tag `v1.1.0`; watch the Release run; verify; record the digest.

## Decisions to approve (recommended: all yes)
- Delete the stub.
- Undated `[1.1.0]` heading.
- Drop v1.0.x support.
- Leave the flaky test, tracked separately.

## Installs
None.
