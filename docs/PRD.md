# PRD: Secure Clinic App

## Problem
A clinic must let patients book appointments and doctors record clinical data, without anyone reading records they have no right to, and with proof of who read what.

This is a portfolio project. **All data is synthetic. No real personal data or secrets, ever.**

## Users
| Role | Needs |
|---|---|
| Patient | Book and cancel, read own records, control which doctors can read them |
| Doctor | Publish availability, handle bookings, write notes and prescriptions |
| Admin | Manage users, without routine access to clinical data |

## Scope for v1.0.0
- OIDC login and role-based access
- Availability, booking, cancellation, accept and refuse, no double booking
- Encrypted clinical notes, prescriptions and attachments, with key rotation
- Patient-controlled consent, tamper-evident audit log, break-glass read
- Metrics dashboard, versioned container image, documented rollback

## Out of scope
Billing, video calls, real notifications, HL7/FHIR, multiple clinics, mobile apps, regulatory certification (HIPAA, GDPR, DPDP), a web UI (v1 is API only), passkeys, Kubernetes.

v1.1.0 is a planned change request, for example appointment reminders and audit export.

## Success criteria
- From a fresh clone, one setup script generates a local `.env` (random secrets, key-encryption key, demo logins), then `docker compose up` works
- CI, CodeQL and Trivy are green on `main`
- Line coverage is at least 80%
- An admin and a doctor without consent both get 403 on clinical data
- Altering an audit record is detected
- Data written before a key rotation still decrypts
- Rollback from v1.1.0 to v1.0.0 takes minutes and passes a smoke test
