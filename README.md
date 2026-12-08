# Secure Clinic App

[![CI](https://github.com/gagankashyap2/secure-clinic-app/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/gagankashyap2/secure-clinic-app/actions/workflows/ci.yml)

A clinic API for patient, doctor and admin roles, being built. Identity and roles (Phase 2),
appointments (Phase 3) and clinical records (Phase 4) are built: Keycloak sign-in, deny-by-default
role rules, admin user management, appointment slots and bookings, and encrypted notes and
prescriptions. Consent and the audit log are not built yet, so nothing is audited. See the
[plan](docs/PLAN.md).

## Quick start

You need Docker. The setup script creates or completes `.env`: it adds missing keys and replaces
`change-me` placeholders with random values, and leaves every other value alone. It then starts the
stack and adds the users `demo-patient`, `demo-doctor` and `demo-admin`. Do not copy
`.env.example` by hand; run the script.

```bash
bash scripts/setup.sh
```

In PowerShell:

```powershell
powershell -ExecutionPolicy Bypass -File scripts\setup.ps1
```

Keycloak imports the realm only into a new container. After `keycloak/clinic-realm.json` changes,
run `docker compose up -d --force-recreate keycloak` and the setup script again; this discards
the local Keycloak users. Clinical records belong to those user ids, so the new users cannot read
them.

Check the app at <http://localhost:8080/actuator/health>, the only endpoint open without a token.
Keycloak is at <http://localhost:8081>. Both listen on this machine only, over plain HTTP, with
Keycloak in development mode. This setup is not for deployment.

The app stores slots, bookings and clinical records in PostgreSQL and creates the tables with Flyway
at start. The database keeps its data in a Docker volume, which remembers the password it was first
created with: if `.env` is recreated later, the app can no longer sign in to the old database.

Recreating `.env` also generates a new clinical key (see [Encryption keys](#encryption-keys)). Records
written under the old key cannot be read with it, and the app refuses to start on them. Keep a copy
of the old `CLINICAL_KEK_KEYS_JSON` before deleting `.env`.

## Try the API

Demo passwords are in `.env`. The setup script enables the password grant for the local demo, so
you can get a token (valid for five minutes) like this:

```bash
sed -n 's/^DEMO_PATIENT_PASSWORD=//p' .env | tr -d '\r\n' |
  curl http://localhost:8081/realms/clinic/protocol/openid-connect/token \
    -d grant_type=password -d client_id=clinic-demo -d username=demo-patient \
    --data-urlencode password@-
```

The password reaches `curl` on standard input, so it does not appear in the process list.

Send the `access_token` as `Authorization: Bearer <token>`.

| Request | Roles | Body |
|---|---|---|
| `GET /api/me` | any | |
| `POST /api/admin/users` | admin | `username`, `email`, `firstName`, `lastName`, `role` |
| `PUT /api/admin/users/{id}/enabled` | admin | `enabled` |
| `PUT /api/admin/users/{id}/role` | admin | `role` |

Creating a user returns a one-time password, shown only once. The new user must change it at
<http://localhost:8081/realms/clinic/account> before signing in (at least 12 characters).
Disabling a user ends their sessions. Disabling a user or changing a role takes full effect when
their current access token expires.

### Appointments

| Request | Role | Input |
|---|---|---|
| `POST /api/slots` | doctor | `start`, `end` (such as `2030-01-31T09:00:00Z`) |
| `DELETE /api/slots/{id}` | doctor | |
| `GET /api/doctor/slots` | doctor | |
| `GET /api/doctor/bookings` | doctor | |
| `POST /api/bookings/{id}/accept`, `.../refuse` | doctor | |
| `GET /api/slots` | patient | |
| `POST /api/bookings` | patient | `slotId`, header `Idempotency-Key` (a UUID) |
| `GET /api/bookings`, `GET /api/bookings/{id}` | patient | |
| `POST /api/bookings/{id}/cancel` | patient | |

- Slots last 15 to 120 minutes, start within 90 days and do not overlap for one doctor.
- A slot has at most one requested or accepted booking. A patient has at most 3 of these for
  appointments that have not ended.
- A requested booking can be accepted, refused or cancelled; an accepted one can only be cancelled.
- Nothing can be published, removed, booked, accepted, refused or cancelled once the slot has started.
- A slot with a requested or accepted booking cannot be removed.
- Repeating a successful booking request with the same key returns that booking with its current
  status. A failed request does not use up the key.
- Slots and bookings of other users answer 404, like missing ones.
- Errors are problem details with the reason in `detail`: 400 invalid input, 409 conflict or limit,
  422 key already used for another slot, 413 body over 16 KB, 503 no database connection.
- Lists take `page` (from 0) and `size` (at most 50, the default). The slot lists show upcoming
  slots; the booking lists show the latest appointments first. `GET /api/doctor/bookings` also takes
  `status` (`REQUESTED`, `ACCEPTED`, `REFUSED` or `CANCELLED`).

Not built: notifications, slot editing, recurring slots and rate limiting. Disabling a doctor does
not remove their open slots, which stay bookable.

### Clinical records

| Request | Role | Input |
|---|---|---|
| `POST /api/notes` | doctor | `patientId`, `appointmentId`, `content`; header `Idempotency-Key` |
| `POST /api/prescriptions` | doctor | `patientId`, `appointmentId`, `medication`, `dose`, `instructions`; header `Idempotency-Key` |
| `GET /api/notes`, `GET /api/notes/{id}` | patient | |
| `GET /api/prescriptions`, `GET /api/prescriptions/{id}` | patient | |
| `POST /api/admin/clinical-records/rotate` | admin | |

- `appointmentId` is the id of a booking. It must be accepted, between this doctor and this patient,
  and its slot must have started and ended no more than 24 hours ago. Anything else answers 404.
- Text limits: `content` 4000 characters, `medication` and `dose` 200, `instructions` 2000.
- `Idempotency-Key` is a UUID, unique per doctor. Repeating a successful request with the same key
  returns the same `id`, even after the 24 hours. The same key with anything different answers 422.
- Records cannot be edited or deleted.
- Patients see only their own records, newest first, with `page` and `size` as above. Another
  patient's record answers 404, like a missing one. Admins get 403.
- A stored record that fails its integrity check answers 500, and so does a list that contains it.

## Encryption keys

Note content, medication, dose and instructions are encrypted with AES-256-GCM, each record under its
own data key. That data key is stored encrypted (wrapped) by a key-encryption key (KEK) that stays
outside the database. Ids and timestamps are not encrypted. See
[ADR 0002](docs/adr/0002-envelope-encryption.md).

**Losing the KEK makes records permanently unreadable. There is no recovery.** Back it up apart from
the database, and keep old KEKs for as long as any backup that needs them.

### Setup

| Variable | Value |
|---|---|
| `CLINICAL_KEK_KEYS_JSON` | JSON map of version to Base64 32-byte key: `{"1":"<key>"}` |
| `CLINICAL_KEK_ACTIVE_VERSION` | the version that wraps the keys of new records (default 1) |

The setup script generates version 1 into `.env`. The app does not start if the active version is
missing, if a version used by stored records is missing, or if a key differs from the one first used
under its version number (a check value per version is stored in the database). Never reuse a version
number for another key. A mistyped key that the app has started with takes that number: correct it
under the next one.

### Rotation

1. Back up the database and the current keys.
2. Generate a key, for example with `openssl rand -base64 32`. **Back it up apart from the database,
   and check you can read the copy back, before going on.** After rotation the old key cannot open
   anything that was re-wrapped.
3. Add it to `CLINICAL_KEK_KEYS_JSON` as the next version, leaving the active version unchanged:
   `{"1":"<old key>","2":"<new key>"}`. Restart **every** instance (locally,
   `docker compose up -d app`). Distribute the new key everywhere before activating it: an instance
   without it cannot read records written with it.
4. Set `CLINICAL_KEK_ACTIVE_VERSION=2` and restart every instance.
5. Once no instance runs with the old active version, send `POST /api/admin/clinical-records/rotate`
   with an admin token. It re-wraps the data keys of all older records, leaving the encrypted fields
   as they are, and answers counts only: `{"rotated":12,"failed":0}`. It is safe to repeat. It is one
   long request: if it times out, wait for it to finish, then send it again.
6. `failed` counts rows that could not be unwrapped and were left as they were. Find them, for
   active version 2, with:

   ```sql
   select 'notes', id from notes where key_version < 2
   union all select 'prescriptions', id from prescriptions where key_version < 2;
   ```

   Restore such a row from a backup that reads correctly, then rotate again. The app has no way to
   delete a record, and it does not start without every key that a stored row names, so keep the
   old key while any such row remains.
7. When no record uses the old version and no backup you might restore needs it, remove it from
   `CLINICAL_KEK_KEYS_JSON`. Check with:

   ```sql
   select key_version from notes union select key_version from prescriptions;
   ```

Rotation protects against a leaked KEK only for the future. It does not help if a data key has
leaked, or if someone already holds both an old KEK and an old copy of the database.

### Restore

1. Stop every app instance; keys are checked only at start.
2. Restore the whole database, including `clinical_key_check`, from one backup. Keep the same Keycloak
   users: records belong to their ids.
3. Configure every key version that the records in that backup use, with the same version numbers.
4. Start the app. If it stops with a clinical KEK error, the keys or the check values do not match the
   records: supply the right ones. Do not edit or delete the check values.
5. If the backup predates a rotation, rotate again.

## Run tests

With JDK 21 and Docker running (the tests start a real PostgreSQL and a real Keycloak):

```bash
./mvnw verify
```

On Windows, use `.\mvnw.cmd verify`.

## Architecture

[docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) shows the target design.

## Security

This project uses synthetic data only and is not for real patients. Never commit secrets or
`.env` files. See [SECURITY.md](SECURITY.md).

## License

[MIT](LICENSE)
