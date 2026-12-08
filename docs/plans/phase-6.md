# Phase 6: Attachments and ops (US-12, US-13)

Gate: dashboard shows live metrics.

## API and access
- Doctor: `POST /api/attachments?patientId&appointmentId`, raw `application/octet-stream`, booking-gated (404).
- Patient: `GET /api/attachments[/{id}]`; own only (404).
- Doctor: `GET /api/doctor/patients/{patientId}/attachments[/{id}]`; consent first (403).
- Admin: break-glass lists them; `POST .../break-glass/attachments/{id}` with reason returns one; its audit entry names the file.
- Audit writes, lists, reads, denials; fail closed. Runtime: SELECT/INSERT, wrapped-key UPDATE.

## Encryption
- ADR 0002: `RecordType.ATTACHMENT`; AAD, rotation, key check include it.
- Store holds ciphertext; Postgres holds wrapped DEK, nonce, type, size. Random id is object key.
- Buffer whole file; verify GCM tag before sending anything. Never `CipherInputStream`.
- No filenames or plaintext hashes stored.

## Limits
- 5 MiB; PDF/PNG/JPEG by leading bytes (415). Headers and names ignored.
- Size filter: larger limit for this route only; four concurrent files. Multipart stays disabled.
- Download: detected type, `attachment`, generated name, `nosniff`, `no-store`, CSP sandbox.
- Pin SDK and JDK HTTP logging; extend the log test.
- SDK: path-style, checksums only when required, exclude Apache/Netty clients.

## Ordering
Booking lock, store PUT (timeout), row, audit lock last, commit, head. Never delete: head failure follows commit. Orphans stay unreadable. Replay compares decrypted bytes; key unique per doctor across record types.

## Storage and backup
Private network, no published ports, always authenticated (SeaweedFS defaults open). `migrate` creates the bucket; app gets bucket-only rights. Back up database first, then stopped store.

## Metrics
Management port 9091, unpublished; health also `/healthz` on 8080. Prometheus unpublished; Grafana on localhost, password, no anonymous. Templated URI labels; no ids.

## Install (needs approval)
- `chrislusf/seaweedfs:4.57@sha256:ac75168c58bd25cb9a01ae7e41647373c53a20894ed5696f3aa2d17f12a29e6f`
- `prom/prometheus:v3.13.6-distroless@sha256:87693aa00ec4c4460b9ee0d24ae687a456c6c05a3969a6ef094e5252789fd1e7`
- `grafana/grafana:13.3.3@sha256:0446304a3080a17bd1a795e37471547791d04ca3a72f40279013202e04a61e64`
- `software.amazon.awssdk:s3:2.60.1`, `url-connection-client:2.60.1`
- `io.micrometer:micrometer-registry-prometheus:1.18.0`

MinIO rejected: archived, Docker Hub image gone. Unverified: SeaweedFS advisory fixes, SDK compatibility.

## Tests
|Checkbox|Test|Removed control|
|-|-|-|
|12 encrypted|marker absent; swapped object fails; rotation|encryption/AAD/type|
|12 consent|403/404; revoke; audit failure|each check|
|12 limits|oversize, spoofed type|filter/detection|
|13 live|dashboard queries return data|scrape/registry|
|13 private|8080/anonymous store refused; ports; labels|port/auth/templates|

Also: headers, logs, privileges, replay, orphan after failed commit.

## Decisions to approve
1. Install list? Yes.
2. SeaweedFS over RustFS (young), Garage (AGPL)? Yes.
3. AWS SDK, no Tika? Yes.
4. PDF/PNG/JPEG, 5 MiB, no malware scan? Yes.
5. Drop filenames? Yes.
6. Keep orphans? Yes.
7. `/healthz` replaces public `/actuator/health`? Yes.
