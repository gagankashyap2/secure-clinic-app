# Phase 7: Release v1.0.0 (US-15)

## Coverage
JaCoCo `check` in `verify`: bundle line coverage at least 80%, unit and integration tests. Excluded: `SecureClinicApplication`. `CoverageGateTest` reads `pom.xml` and fails if the rule or 0.80 is missing.

## ZAP
New CI job on pull requests and `main`: `bash scripts/setup.sh`, then ZAP baseline (passive) against `http://localhost:8080`, unauthenticated surface only. Any alert not in `.zap/rules.tsv` fails. Each IGNORE has a reason and date, changes only by reviewed PR and is re-read each release. About 8 minutes.

## Release workflow
`release.yml`, trigger `push: tags: v*.*.*` only, so no pull request can start it. Top-level `permissions: {}`; the job gets `contents: write`, `packages: write`, `id-token: write`. No stored secrets.
1. Refuse unless the tag is annotated, GitHub reports it verified, its commit is on `main` with CI passed, and the image tag is not yet in GHCR.
2. `./mvnw verify`, build, Trivy (fail HIGH/CRITICAL).
3. Push `ghcr.io/gagankashyap2/secure-clinic-app:1.0.0` (no `latest`); record the digest.
4. Trivy writes a CycloneDX SBOM of the image (OS and Maven libraries).
5. Cosign keyless: sign the digest, attest the SBOM.
6. `gh release create`: changelog, digest, SBOM.

## Verify (reviewer)
- Tag: `git tag -v`.
- Image: `cosign verify` and `cosign verify-attestation --type cyclonedx` on the digest, pinned to `release.yml` on a `v` tag and the GitHub OIDC issuer.

## Docs
- README: setup script then compose (plain `docker compose up` lacks `.env`; amend PLAN wording).
- `CHANGELOG.md` 1.0.0 = release notes.
- ADR 0001, 0003: Accepted.
- Threat model: supply-chain row. SECURITY.md: supported v1.0.x, verification.
- `docs/runbooks/rollback.md` stub: redeploy by digest.

## Maintainer steps, in order
1. Merge the PR.
2. Require the ZAP job; add a `v*` tag ruleset (maintainer creates only).
3. Add a signing key to GitHub and git.
4. On `main`: `git tag -s v1.0.0`; `git push origin v1.0.0`.
5. After the run, make the package public and linked to the repo (irreversible).
6. Verify from a fresh clone.

## Tests
|Checkbox|Check|Removed control|
|-|-|-|
|Coverage|`verify`; `CoverageGateTest`|rule, exclusion|
|ZAP|CI job; rules review|job, ignores|
|Tag, SBOM, image|workflow refusals; verify|signature, attestation|
|README|setup in ZAP job|steps|

## Install (needs approval)
- `org.jacoco:jacoco-maven-plugin:0.8.16`, EPL-2.0
- `ghcr.io/zaproxy/zaproxy:2.17.1`, digest-pinned, Apache-2.0
- `sigstore/cosign-installer` v4.1.4 (cosign v3.1.5), Apache-2.0

Unverified: licences, ZAP digest, GHCR tag immutability.

## Decisions to approve
1. Install list? Yes.
2. Unauthenticated baseline? Yes.
3. Trivy SBOM, no CycloneDX plugin? Yes.
4. Keyless cosign? Yes.
5. Setup-script README? Yes.
