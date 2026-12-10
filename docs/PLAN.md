# Secure Clinic App: Goal and Plan (v1 -> change -> rollback -> v2)

## Goal
A small, production-style clinic app with patient / doctor / admin roles where clinical data is encrypted, access is consent-based, every access is audited, and the whole thing ships through a strict CI/CD pipeline. Synthetic data only. Public GitHub repo: `secure-clinic-app`.
Success = a reviewer clones it, runs the setup script (which starts the stack with `docker compose`), sees green CI, security scans, 80%+ coverage, a tagged v1.0.0, a documented rollback, and a v1.1.0 that improves on it.

## Stack (only proven, widely used in industry)
Java 21 LTS + Spring Boot 4.x (4.2.0 at project start), Spring Security + OAuth2 Resource Server, Keycloak (OIDC), PostgreSQL + Flyway, JPA/Hibernate, Maven (via Maven Wrapper), JUnit + Mockito + Testcontainers, Docker + Compose, GitHub Actions, CodeQL, Trivy, Dependabot, Prometheus + Grafana (Actuator/Micrometer), AES-256-GCM envelope encryption (Vault Transit or cloud-KMS pattern; Vault only if time allows, else app-level KEK from env with the same interface), SeaweedFS (S3 API) for attachments, Angular or simple React UI only after v1.1.0.
Dropped for now (not yet proven/common enough for entry-level hiring): passkeys, post-quantum, OPA/Cedar, Argo CD, Kubernetes.

## Roles and rules
- Patient: books/cancels, sees own records, grants/revokes doctor access.
- Doctor: sets availability, accepts/refuses, writes prescriptions/notes, reads only records of patients who granted access.
- Admin: manages users; has no normal access to clinical data (403). The only exception is a separate emergency "break-glass" read that requires a reason and is audited.
- No double booking (partial unique index on active bookings + optimistic lock).

## Phases (strict gate at each: do not move on until the gate passes)
| # | Phase | Work | Gate |
|---|---|---|---|
| 0 | Plan | This doc, PRD, user stories as GitHub issues, threat model (STRIDE), ADRs | You approve plan |
| 1 | Foundation | Repo, branch protection, templates, CI (build, test, CodeQL, Trivy, Dependabot), Dockerfile, compose, health endpoint | CI green on main, v0.1.0 |
| 2 | Identity and roles | Keycloak realm, JWT validation, role matrix | 403 tests for wrong roles pass |
| 3 | Appointments | Slots, booking, no double booking, idempotency key | Concurrency test passes |
| 4 | Clinical data and encryption | Notes/prescriptions, envelope encryption, key rotation | Rotate key, old data still decrypts; no PII in logs test |
| 5 | Consent and audit | Patient grants to doctors, hash-chained audit log + verify endpoint, break-glass | Admin 403, ungranted doctor 403, tampering detected |
| 6 | Attachments and ops | Encrypted uploads to S3-compatible storage (SeaweedFS), Prometheus/Grafana dashboard | Dashboard shows live metrics |
| 7 | Release v1.0.0 | Docs, README, coverage gate, ZAP scan, SBOM, signed tagged release, image on GHCR | Full pipeline green, release published |
| 8 | Change request | Planned v1.1 change (e.g. appointment reminders + audit export) via normal PR flow | Merged, CI green |
| 9 | Rollback drill | Deploy v1.1.0, deliberately ship a bug, roll back to v1.0.0 (redeploy the v1.0.0 image tag; schema stays, forward-fix only), document runbook and incident note | Rollback done in minutes, verified by smoke test |
| 10 | Release v1.1.0 | Fix, re-release with changelog | Tagged release, pipeline green |

## Working rules (strict)
- Each phase: plan in an issue, branch, small PRs, review pass by a separate read-only reviewer agent, CI green, merge, tag when needed.
- No phase starts before the previous gate passes. A failing check is fixed, never skipped.
- Conventional Commits, squash merge, no force-push to main, no secrets, synthetic data only.
- Token discipline: plan first, one slice per session, handoff file, Haiku for exploration/tests, Sonnet for building, wrapper scripts that print only failures.

## Rollback approach (decided up front)
Immutable versioned images on GHCR; deploy by tag. Database changes follow expand/contract (backward-compatible migrations), so rolling the app back never needs a destructive DB change. Runbook in /docs/runbooks/rollback.md.

## Timeline
About 4 weeks part-time: phases 1-3 week 1, 4-5 week 2, 6-7 week 3, 8-10 week 4.
