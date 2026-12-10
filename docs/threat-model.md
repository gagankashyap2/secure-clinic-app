# Threat model (STRIDE)

## Assets
Clinical notes, prescriptions and attachments; user identities and roles; consent grants; audit log; encryption keys and credentials.

## Trust boundaries
1. Client to API
2. API to Keycloak
3. API to PostgreSQL and the object store (SeaweedFS)
4. Source repository and CI to the published image

## Threats
| STRIDE | Threat | Mitigation | Phase |
|---|---|---|---|
| Spoofing | Forged or replayed token | Verify signature, issuer, audience and expiry; short-lived tokens; TLS in any non-local deployment | 2 |
| Spoofing | Password guessing | Keycloak brute-force protection | 2 |
| Tampering | Audit entries edited or deleted | Hash chain with verify endpoint; app database role may only select and insert audit rows, owns nothing and is checked at start; chain head recorded outside the database and checked on every append | 5 |
| Tampering | Running app's database credential misused | Separate one-shot migration step holds the owner password; runtime role has per-table and per-column rights only | 5 |
| Repudiation | Clinical data returned without a trace | Access and entry share a transaction; nothing is returned unless the entry commits and the head advances | 5 |
| Information disclosure | Doctor reads a patient who did not agree | Consent read and share-locked on every doctor read; revocation applies to the next request | 5 |
| Information disclosure | Audit log or break-glass reason reveals clinical data | Entries hold ids and codes only, no paths or free text; the reason is encrypted outside the chain | 5 |
| Denial of service | Denied requests flood the audit log | Identical denials within a minute become one counted entry; all requests without a valid token are one kind; bounded memory | 5 |
| Spoofing | Probing with missing or forged tokens, or for other users' bookings and slots | Every 401, 403 and ownership 404 is recorded | 5 |
| Tampering | Emergency access shown to the patient is changed or invented | Verify compares admin, time and reason with the entry and reports an access that has none | 5 |
| Information disclosure | Runtime database password in the database server's log | The migration step sends a SCRAM verifier, never the password | 5 |
| Tampering | Ciphertext copied onto another patient's record | AES-GCM additional data binds each field to record type, record, patient and field, and each wrapped data key to record type, record, patient and key version | 4 |
| Tampering | Wrong or replaced key-encryption key configured | Startup fails if a version in use is missing or a key does not match its stored check value | 4 |
| Tampering | Record written without a current appointment | Accepted booking of this doctor and patient, from slot start to 24 hours after its end, share-locked until the write commits | 4 |
| Tampering | Retried or replayed write creates a duplicate record | `Idempotency-Key` unique per doctor; a different body is refused | 4 |
| Tampering | Malicious dependency or CI action | Dependabot, Trivy, CodeQL, actions pinned by commit SHA, least-privilege workflow tokens | 1 |
| Tampering | Tampered or substituted release artifact (image, tag, SBOM) | Release workflow starts only from a pushed `v*.*.*` tag, refuses an unsigned, unannotated or off-main tag, a commit without green CI and an existing image tag; the image is scanned by Trivy, pushed by digest with no `latest`, signed and its CycloneDX SBOM attested with keyless cosign; consumers verify against the workflow identity; no stored signing secrets | 7 |
| Elevation of privilege | Admin takes over a patient or doctor account to read records | API offers no password, email, MFA or impersonation actions; app admins have no Keycloak console access | 2 |
| Elevation of privilege | Keycloak service account credential stolen | Minimum rights, secret outside the repo, never logged | 2 |
| Repudiation | User denies reading or changing a record | Audit actor, action, target, time and outcome | 5 |
| Information disclosure | Database or backup stolen | Envelope encryption of note content, medication, dose and instructions; key-encryption key stored apart from the data; no stored hash of clinical text | 4 |
| Information disclosure | Reading another user's record by changing an ID | Check ownership or consent on every request; negative tests per endpoint | 2-5 |
| Information disclosure | Personal data in logs or error responses | Request bodies parsed without quoting them, redacted `toString`, raw-request and path logging pinned to INFO, constant error text, log-content test | 4 |
| Information disclosure | Object store or its backup stolen | The store holds AES-GCM ciphertext only; wrapped data keys and nonces are in the database, the key-encryption key in neither; no file names or content hashes anywhere | 6 |
| Tampering | Stored file changed, swapped or moved to another record | The whole file is decrypted and its tag verified before any byte is returned; ciphertext and data key are bound to record type, record and patient | 6 |
| Information disclosure | Object store used by someone else on the network | Private network shared with the app and migrate only, no published port; only the S3 port serves remote callers (master, volume and filer on loopback); every request authenticated; the app may only put and get objects, setup may only create the bucket | 6 |
| Elevation of privilege | SeaweedFS advisories with no fixed version listed (GHSA-25hp-4mw7-9c75 S3 Tables, Iceberg and Lance without authentication; GHSA-p983-2j86-34vj STS credentials recoverable from the token) | No signing key, IAM config, IAM API, STS, catalog ports, SFTP, admin server or workers; tests start the shipped image and script and assert the described requests are refused | 6 |
| Information disclosure | Uploaded file runs in a browser as script | Type taken from the leading bytes (PDF, PNG, JPEG only); downloads are `attachment`, with a generated name, `nosniff`, `no-store` and a CSP sandbox | 6 |
| Information disclosure | Metrics or management endpoints reached from outside | Separate management port, unpublished; the API port answers only `/healthz`; Prometheus unpublished; Grafana on loopback with a password and no anonymous access; labels are route templates | 6 |
| Information disclosure | Secret committed to the public repo | `.env` ignored, placeholders only, GitHub secret scanning and push protection | 1 |
| Denial of service | Request flood or huge upload | Request size limits (5 MiB for a file), at most four files in memory at once and two per user, a total time limit on an upload, pagination, rate limiting at the edge | 3, 6 |
| Denial of service | Patient books every slot | Limit active bookings per patient | 3 |
| Elevation of privilege | Admin reads clinical data | Normal endpoints deny admins; break-glass is separate, reasoned and audited | 5 |
| Elevation of privilege | Admin grants themselves the doctor role | Audit role changes; a clinical read still needs patient consent | 2, 5 |
| Elevation of privilege | Container escape or misuse | Non-root container, minimal runtime image, image scanning | 1 |
| Information disclosure | Reminder shows another user's appointment, or more than its time | Caller id taken from the token only; own accepted bookings only; response is the booking id, start and end; admins refused and the refusal recorded | 8 |
| Information disclosure | Audit export leaks text, or goes to a non-admin | Admin role rule with the refusal recorded; fixed columns of ids, codes and hashes, never reasons, names, clinical text or request paths | 8 |
| Tampering | Spreadsheet formula in an exported cell | A cell starting with `=`, `+`, `-`, `@`, tab or CR gets a leading `'`; quotes, commas and line breaks are escaped | 8 |
| Denial of service | Huge audit export | Range of at most 31 days and 5000 entries; more is refused with 422, never cut short | 8 |
| Repudiation | Audit export taken without a trace | The `AUDIT_EXPORT` entry is committed and anchored before any data is sent; if that fails the answer is 503 with no data | 8 |

## Accepted risks (portfolio scope)
- Whoever controls the host controls the environment-supplied key. A real deployment needs a KMS or Vault.
- Losing the key-encryption key loses every clinical record.
- Ids, the writing doctor and timestamps on a record are neither encrypted nor authenticated, so someone with database write access can change them, or delete records, unnoticed.
- Re-wrapping data keys does not help if a data key itself has leaked.
- One record that fails to decrypt fails the whole list that contains it.
- The log test covers specific verbose settings. Raising other loggers, or overriding the pinned ones, can put request data in the log; Hibernate bind (`org.hibernate.orm.jdbc.bind`) or Spring JDBC tracing would log patient, doctor and record ids.
- Someone with full database control can rewrite the whole audit chain; only the externally recorded head reveals it.
- Someone with access to the host or the running app can rewrite the chain and the head file together. The app can also insert false entries.
- The head file is local, so only one app instance is supported. Losing it stops audited requests until an operator re-anchors, and re-anchoring cannot detect entries already cut from the end.
- An entry committed but never written to the head (a stop between the two) could be removed unnoticed.
- A killed process, or a log that cannot be written at shutdown, loses the counts of repeated denials not yet written. A denial is still refused when it cannot be recorded.
- A flood of distinct denied requests (for example random record, booking or slot ids) writes one entry each; there is no rate limit.
- Entries for requests without a valid token say how many there were, not who sent them or what they asked for. Anyone who can reach the API can cause them.
- When only the head file cannot be written, the request answers 503 although its change is committed: a retried emergency read adds another access, and a user change can leave an intent although Keycloak was never called.
- Every audited request takes one database lock in turn, which limits throughput.
- Consent covers all of a patient's records, does not expire and does not check that the doctor id belongs to a doctor.
- A malicious Keycloak administrator can impersonate any user.
- Keycloak's user-management right also allows password resets, so a stolen service account secret allows account takeover.
- Rate limiting is documented but depends on an edge proxy that the local setup does not include.
- Files are not scanned for malware, and only their first bytes are checked: a file that starts like a PDF or image can contain anything. Downloaders must treat it as untrusted.
- SeaweedFS has many recent advisories, two critical ones without a fixed version. The setup avoids the features they need; a change of image or start script must keep the exposure tests passing, and new advisories must be read.
- The object store's traffic is plain HTTP on its private network. File contents are ciphertext, but the app's store secret and request signatures cross that network.
- A stolen store secret allows overwriting stored files (reads then fail the integrity check). Deleting is refused to the app's identity, but whoever controls the store or host can delete objects, and files have no copy besides backups.
- A failed upload can leave an unreadable object in the store. Nothing removes it.
- The database shows each file's type and exact size, and the store its ciphertext length.
- A signed-in user who sends or reads files very slowly can occupy two of the four file slots; two such users together can occupy all of them, so that others, emergency reads included, get 503.
- Containers on the app's default network (Keycloak, database), on the object_store network (the object store) and on the monitoring network can read the app's metrics and health without a password, and the monitoring network reaches Prometheus without one.
- An internal Docker network has no published ports, but on a Linux Docker host it is still a bridge that processes on that host can reach by container address: they can reach the object store (which still needs a secret), Prometheus and the management port.
- An exported audit file holds ids, roles, actions and times of every entry in its range. Once sent it is outside the app's control; the export entry records who took it and when, not where it went.
- Reminders are worked out on request and nothing is sent. A patient or doctor who does not ask is not reminded.
