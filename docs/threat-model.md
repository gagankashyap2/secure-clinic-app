# Threat model (STRIDE)

## Assets
Clinical notes, prescriptions and attachments; user identities and roles; consent grants; audit log; encryption keys and credentials.

## Trust boundaries
1. Client to API
2. API to Keycloak
3. API to PostgreSQL and MinIO
4. Source repository and CI to the published image
5. API and the local helper script to NVIDIA's trial API (only when switched on)

## Threats
| STRIDE | Threat | Mitigation | Phase |
|---|---|---|---|
| Spoofing | Forged or replayed token | Verify signature, issuer, audience and expiry; short-lived tokens; TLS in any non-local deployment | 2 |
| Spoofing | Password guessing | Keycloak brute-force protection | 2 |
| Tampering | Audit entries edited or deleted | Hash chain with verify endpoint; app database user cannot update or delete audit rows; chain head recorded outside the database | 5 |
| Tampering | Ciphertext copied onto another patient's record | AES-GCM additional data binds ciphertext to patient and record | 4 |
| Tampering | Malicious dependency or CI action | Dependabot, Trivy, CodeQL, actions pinned by commit SHA, least-privilege workflow tokens | 1 |
| Elevation of privilege | Admin takes over a patient or doctor account to read records | API offers no password, email, MFA or impersonation actions; app admins have no Keycloak console access | 2 |
| Elevation of privilege | Keycloak service account credential stolen | Minimum rights, secret outside the repo, never logged | 2 |
| Repudiation | User denies reading or changing a record | Audit actor, action, target, time and outcome | 5 |
| Information disclosure | Database or backup stolen | Envelope encryption; key-encryption key stored apart from the data | 4 |
| Information disclosure | Reading another user's record by changing an ID | Check ownership or consent on every request; negative tests per endpoint | 2-5 |
| Information disclosure | Personal data in logs or error responses | No request bodies in logs, generic errors, log-content test | 4 |
| Information disclosure | Note text sent to a third-party model that logs it and may train on it | Off by default; synthetic data only; doctor only; nothing stored; key, note and summary never logged; no upstream text in errors | 4 |
| Tampering | Model invents facts or follows instructions hidden in a note | Note passed as data; facts-only prompt; unsupported words and numbers flagged; unfinished answers refused; a clinician reads the note | 4 |
| Information disclosure | Secret committed to the public repo | `.env` ignored, placeholders only, GitHub secret scanning and push protection | 1 |
| Denial of service | Request flood or huge upload | Request and file size limits, pagination, rate limiting at the edge | 3, 6 |
| Denial of service | Patient books every slot | Limit active bookings per patient | 3 |
| Elevation of privilege | Admin reads clinical data | Normal endpoints deny admins; break-glass is separate, reasoned and audited | 5 |
| Elevation of privilege | Admin grants themselves the doctor role | Audit role changes; a clinical read still needs patient consent | 2, 5 |
| Elevation of privilege | Container escape or misuse | Non-root container, minimal runtime image, image scanning | 1 |

## Accepted risks (portfolio scope)
- Whoever controls the host controls the environment-supplied key. A real deployment needs a KMS or Vault.
- Someone with full database control can rewrite the whole audit chain; only the externally recorded head reveals it.
- A malicious Keycloak administrator can impersonate any user.
- Keycloak's user-management right also allows password resets, so a stolen service account secret allows account takeover.
- Rate limiting is documented but depends on an edge proxy that the local setup does not include. Only note summaries are limited in the app, in memory: the counts reset on restart and are not shared between instances.
- The summary check compares words. It does not detect omissions (such as a dropped allergy), a dropped negation, swapped values, or injected instructions that omit facts or reuse the note's words.
