# Secure Clinic App

[![CI](https://github.com/gagankashyap2/secure-clinic-app/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/gagankashyap2/secure-clinic-app/actions/workflows/ci.yml)

A clinic API for patient, doctor and admin roles, being built. Identity and roles (Phase 2),
appointments (Phase 3), clinical records (Phase 4), consent and audit (Phase 5) and attachments and
operations (Phase 6) are built: Keycloak sign-in, deny-by-default role rules, admin user management,
appointment slots and bookings, encrypted notes, prescriptions and attached files, patient-controlled
consent, emergency access, a tamper-evident audit log and a metrics dashboard. See the
[plan](docs/PLAN.md).

## Quick start

You need Docker. The setup script creates or completes `.env`: it adds missing keys and replaces
`change-me` placeholders with random values, and leaves every other value alone. It then starts the
stack and adds the users `demo-patient`, `demo-doctor` and `demo-admin`. Do not copy
`.env.example` by hand; run the script. A plain `docker compose up` does not work on a fresh clone:
the compose file needs the `.env` values that only the script creates. Use the script first, then
`docker compose` for everything later (stop, logs, restart).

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

Check the app at <http://localhost:8080/healthz>, the only endpoint open without a token. Keycloak is
at <http://localhost:8081> and the [dashboard](#monitoring) at <http://localhost:3000>. All three
listen on this machine only, over plain HTTP, with Keycloak in development mode. Nothing else is
published. This setup is not for deployment.

The app stores its data in PostgreSQL. Before the app starts, the one-shot `migrate` service creates
or upgrades the tables with Flyway, signed in as the owner (`POSTGRES_USER`), and creates or updates
the restricted role `clinic_runtime`. The app signs in only as that role
(`DB_RUNTIME_PASSWORD`) and refuses to start with the owner, a superuser or any wider right. The
database keeps its data in a Docker volume, which remembers the owner password it was first created
with: if `.env` is recreated later, `migrate` can no longer sign in to the old database.

The audit log's head is a file on a second volume, `audit_head`. See [Audit log](#audit-log). Attached
files are on a third, `object_data`. See [Object store](#object-store).

### Upgrading an existing install

Back up the database, then run the setup script again. It adds any missing keys
to `.env`, `migrate` upgrades the database in place, and the app starts. No volume has to be reset. If
the stack does not start, see `docker compose logs migrate`.

**Take the backup before you pull Phase 6.** The new compose file needs values that your `.env` does
not have until the setup script adds them, and meanwhile `docker compose` may refuse to run commands.

```bash
export MSYS_NO_PATHCONV=1   # Git Bash only
mkdir -p backup
docker compose exec -T db sh -c 'pg_dump -U "$POSTGRES_USER" -Fc -f /tmp/clinic.dump "$POSTGRES_DB"'
docker compose cp db:/tmp/clinic.dump backup/clinic.dump
docker compose exec -T db rm /tmp/clinic.dump
```

Already pulled? Name the database container itself instead: `docker ps` shows it, usually
`secure-clinic-app-db-1` (start it with `docker start` if it is stopped). In the commands above, replace
`docker compose exec -T db` with `docker exec secure-clinic-app-db-1`, and
`docker compose cp db:` with `docker cp secure-clinic-app-db-1:`.

Upgrading to Phase 6 adds the object store, Prometheus and Grafana, with their volumes. The setup
script adds `OBJECT_STORE_SETUP_SECRET`, `OBJECT_STORE_APP_SECRET`, `GRAFANA_PORT` and
`GRAFANA_ADMIN_PASSWORD`; `migrate` adds the `attachments` table and creates the bucket. Two things
change for you:

- Health moved from `/actuator/health` to `/healthz`. Update anything that calls it.
- Port 3000 must be free for Grafana, or set another `GRAFANA_PORT` in `.env` first.

Going back to an older version is possible: it ignores the new table, but cannot serve the files, and
it cannot rotate their keys. Keep every key version until you are back on this version.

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
| `GET /api/admin/audit/verify` | admin | |
| `GET /api/admin/audit/export?from=...&to=...` | admin | ISO instants, both required; see [Audit export](#audit-export) |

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
  422 key already used for another slot, 413 body over 16 KB (64 KB for new notes and
  prescriptions), 503 no database connection or no audit log.
- Lists take `page` (from 0) and `size` (at most 50, the default). The slot lists show upcoming
  slots; the booking lists show the latest appointments first. `GET /api/doctor/bookings` also takes
  `status` (`REQUESTED`, `ACCEPTED`, `REFUSED` or `CANCELLED`).

Not built: email or push notifications (see [Reminders](#reminders)), slot editing, recurring slots and rate limiting. Disabling a doctor does
not remove their open slots, which stay bookable.

### Reminders

| Request | Role | Input |
|---|---|---|
| `GET /api/reminders` | patient, doctor | `hours` (1 to 72, default 24) |

- Lists the caller's own accepted appointments that start within the next `hours`, soonest first,
  as `id` (the booking), `start` and `end`. Nothing else: no names, ids of other users, reasons or notes.
- The caller is always the token's user; there is no id parameter. An admin gets 403, recorded as a
  denial. `hours` outside 1 to 72, or not a whole number, answers 400.
- Reminders are worked out when asked. Nothing is sent: there is no email, push message or scheduler.

### Clinical records

| Request | Role | Input |
|---|---|---|
| `POST /api/notes` | doctor | `patientId`, `appointmentId`, `content`; header `Idempotency-Key` |
| `POST /api/prescriptions` | doctor | `patientId`, `appointmentId`, `medication`, `dose`, `instructions`; header `Idempotency-Key` |
| `GET /api/notes`, `GET /api/notes/{id}` | patient | |
| `GET /api/prescriptions`, `GET /api/prescriptions/{id}` | patient | |
| `GET /api/doctor/patients/{patientId}/notes`, `.../notes/{id}` | doctor with consent | |
| `GET /api/doctor/patients/{patientId}/prescriptions`, `.../prescriptions/{id}` | doctor with consent | |
| `POST /api/admin/clinical-records/rotate` | admin | |

- `appointmentId` is the id of a booking. It must be accepted, between this doctor and this patient,
  and its slot must have started and ended no more than 24 hours ago. Anything else answers 404.
- Text limits: `content` 4000 characters, `medication` and `dose` 200, `instructions` 2000. A
  character is a Unicode code point, so an emoji counts once. These two routes accept bodies up to
  64 KB, the others 16 KB.
- `Idempotency-Key` is a UUID, unique per doctor. Repeating a successful request with the same key
  returns the same `id`, even after the 24 hours. The same key with anything different answers 422.
- Records cannot be edited or deleted.
- Patients see only their own records, newest first, with `page` and `size` as above. Another
  patient's record answers 404, like a missing one. Admins get 403.
- A stored record that fails its integrity check answers 500, and so does a list that contains it.

### Attachments

| Request | Role | Input |
|---|---|---|
| `POST /api/attachments?patientId={id}&appointmentId={id}` | doctor | the file as the raw body, `Content-Type: application/octet-stream`, header `Idempotency-Key` |
| `GET /api/attachments`, `GET /api/attachments/{id}` | patient | |
| `GET /api/doctor/patients/{patientId}/attachments`, `.../attachments/{id}` | doctor with consent | |
| `POST /api/admin/patients/{patientId}/break-glass/attachments/{id}` | admin | `reason` |

```bash
curl http://localhost:8080/api/attachments?patientId=$PATIENT\&appointmentId=$BOOKING \
  -H "Authorization: Bearer $TOKEN" -H "Idempotency-Key: $(uuidgen)" \
  -H 'Content-Type: application/octet-stream' --data-binary @synthetic.pdf
```

- The appointment, consent, ownership and idempotency rules are the ones for notes. A key is used for
  one record of any kind.
- PDF, PNG and JPEG only, recognised by their first bytes (else 415), at most 5 MiB (else 413).
  Whatever the request says about the type or name is ignored, and no file name is stored.
- **Files are not scanned for malware.** Treat a download as untrusted.
- A list answers `id`, `createdAt`, `contentType` and `size`. One file is returned as a download with a
  generated name.
- Each file is held in memory whole, so at most four uploads or downloads run at once, and at most two
  of one user's; the next one answers 503. So does any file request while the object store is
  unavailable.
- An upload must arrive within 60 seconds in total, else 408.
- Files cannot be edited or deleted. An upload that fails after the file reached the store leaves an
  unreadable object behind.

### Consent

| Request | Role | Input |
|---|---|---|
| `PUT /api/consents/{doctorId}` | patient | |
| `DELETE /api/consents/{doctorId}` | patient | |
| `GET /api/consents` | patient | |

- A grant lets that doctor read **all** of the patient's notes, prescriptions and attachments,
  including ones written by others, until the patient revokes it. It does not expire. The doctor id is
  not checked against Keycloak.
- Without a grant a doctor's read answers 403, whether or not the record exists. Revocation applies
  to the next request; a read already in progress finishes first.
- Writing a note or prescription needs no consent: it stays limited to the appointment window.

### Emergency access (break-glass)

| Request | Role | Input |
|---|---|---|
| `POST /api/admin/patients/{patientId}/break-glass` | admin | `reason` |
| `GET /api/break-glass` | patient | |

- This and the single-file route under [Attachments](#attachments) are the only ways an admin reads
  clinical data. It needs no consent and answers
  `{"id": ..., "notes": [...], "prescriptions": [...], "attachments": [...]}`, with `page` and `size` as
  above. Every page is a new access with its own reason, entry and listing.
- Attachments are listed, not included. Reading one file is a separate access with its own reason; the
  log then holds the access and, beside it, an entry that names the file.
- `reason` is 10 to 500 characters. It is stored encrypted, like a record.
- The patient sees each access with its time, the admin's id and the reason.

## Audit log

Every record read and write, consent change, emergency access, key rotation and admin user change is
written to `audit_log`, and so is every denied request: each 401 and 403, and each 404 that refuses
access to a record, an appointment, or a booking or slot that is not the caller's. A doctor removing
their own already removed slot, and booking a slot that is not available, are not denials. All
requests without a valid token (401) are one kind: nothing of the token or the request is kept.
Entries hold ids, roles, actions, outcomes and times, never clinical text, reasons, user names or
request paths. A patient listing their own consents or emergency accesses is not recorded.

- Each entry is chained to the one before by a SHA-256 hash. The app's database role may only add and
  read entries.
- An access and its entry share one transaction, and the newest entry is then recorded in the head
  file. If either cannot be written, the request answers 503 and returns no data.
- If only the head file fails, the database change is already committed despite the 503. Repeating a
  record write with the same `Idempotency-Key`, or a consent change, does no harm. **Repeating an
  emergency read does**: every such attempt is a further access in the patient's list, even though no
  data was returned.
- An admin user change is recorded before Keycloak is called (`INTENT`) and after (`SUCCEEDED` or
  `FAILED`). An intent with no outcome means the result is unknown. If the head file fails for the
  intent, Keycloak is not called, and the log keeps an `INTENT` for a change that never happened.
- A denied request is refused even if it cannot be recorded. The first denial of a kind (same user,
  action, patient, target and reason) is written at once; identical ones in the following minute are
  written as one entry with a count. Failed writes are retried. **Counts not yet written are lost if
  the process is killed**, or if the log cannot be written at shutdown. If more than 1000 kinds are
  pending and none can be written, further ones are counted together without user or ids.
- `GET /api/admin/audit/verify` rechecks the whole chain against the head file and answers
  `{"valid": true, "entries": 42, "problem": null, "sequence": null}`. A false result names the first
  problem and where it is. It also compares each emergency access the patient can see (admin, time and
  reason) with its entry.

The head is what reveals entries cut from the end of the log, so run **one app instance** and protect
the `audit_head` volume. Anyone with access to the host or the running app can rewrite both. For a
check they cannot reach, copy the head file elsewhere from time to time and compare.

### Audit export

`GET /api/admin/audit/export?from=<instant>&to=<instant>` (admin only) answers the entries with
`from <= time < to` as CSV, for rechecking the chain offline. Both bounds are required ISO instants
(such as `2030-01-31T00:00:00Z`) between the years 2000 and 2200, and `from` must be before `to`.

- Columns: `sequence, time, actor_id, role, action, outcome, patient_id, target_id, correlation_id, code,
  occurrences, previous_hash, hash` (hashes in hex). Each entry's `previous_hash` is the `hash` of the one before.
- **Never exported:** clinical text, reasons, user names and request paths. The log holds none of them;
  the export lists these columns and nothing else. The `code` of an emergency read is a digest of its
  encrypted reason, not the reason.
- At most 31 days and 5000 entries. More answers 422 and nothing is sent; narrow the range. An export
  is never cut short.
- The export itself is an `AUDIT_EXPORT` entry, written before any data is sent. If it or the head file
  cannot be written, the answer is 503 with no body; a retry after a failed head write adds a second
  `AUDIT_EXPORT` entry. Patients and doctors get 403, recorded as a denial.
- The range filters on the entry time, which is taken just before the entry's place in the chain. Near a
  boundary the first or last rows can be out of sequence order, so recheck from the first `previous_hash`
  that is in the file.
- A cell that starts with `=`, `+`, `-`, `@`, a tab or a carriage return gets a leading `'`, so a
  spreadsheet shows it as text. Only `code` can be affected, never the hashes. Cells with commas, quotes or
  line breaks are quoted.
- The response is `text/csv`, an `attachment`, `nosniff` and `no-store`. It holds ids and times of every
  entry in range: keep the file as carefully as the log.

### Re-anchoring

If the head file is lost while entries exist, or no longer matches the log, everything that needs an
audit entry answers 503. A mismatch means entries were removed or changed: **find out why first**.
Re-anchoring accepts the log as it is. It checks that the chain is consistent in itself, but cannot
tell whether entries were cut from the end.

1. `docker compose stop app`
2. If a head file exists, it is evidence. Move it aside and keep it (in Git Bash, put
   `MSYS_NO_PATHCONV=1` in front):

   ```bash
   docker compose run --rm --no-deps --entrypoint sh app -c 'mv /var/lib/clinic/audit/head /var/lib/clinic/audit/head.$(date +%s)'
   ```

3. `docker compose run --rm app reanchor`. It refuses to replace a head file or to anchor a broken
   chain, and records the re-anchoring in the log.
4. `docker compose up -d app`

## Encryption keys

Note content, medication, dose, instructions and attached files are encrypted with AES-256-GCM, each
record under its own data key. That data key is stored encrypted (wrapped) by a key-encryption key
(KEK) that stays outside the database. Ids and timestamps are not encrypted. See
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
   union all select 'prescriptions', id from prescriptions where key_version < 2
   union all select 'break_glass', id from break_glass where key_version < 2
   union all select 'attachments', id from attachments where key_version < 2;
   ```

   Restore such a row from a backup that reads correctly, then rotate again. The app has no way to
   delete a record, and it does not start without every key that a stored row names, so keep the
   old key while any such row remains.
7. When no record uses the old version and no backup you might restore needs it, remove it from
   `CLINICAL_KEK_KEYS_JSON`. Check with:

   ```sql
   select key_version from notes union select key_version from prescriptions
   union select key_version from break_glass union select key_version from attachments;
   ```

Rotation protects against a leaked KEK only for the future. It does not help if a data key has
leaked, or if someone already holds both an old KEK and an old copy of the database.

Rotation re-wraps the data keys in the database; the files in the object store do not change.

### Restore

1. Stop every app instance; keys are checked only at start.
2. Restore the whole database, including `clinical_key_check`, from one backup. Keep the same Keycloak
   users: records belong to their ids. Restore the object store from a backup taken **after** that
   database backup (see [Back up and restore](#back-up-and-restore)).
3. Configure every key version that the records in that backup use, with the same version numbers.
4. Run `migrate` (starting the stack does), then start the app. If it stops with a clinical KEK error,
   the keys or the check values do not match the records: supply the right ones. Do not edit or delete
   the check values.
5. A restored database is usually behind the audit head, so audited requests answer 503. Keep the old
   head file and [re-anchor](#re-anchoring). The same applies if the database volume is reset and the
   `audit_head` volume is not.
6. If the backup predates a rotation, rotate again.

## Object store

[SeaweedFS](https://github.com/seaweedfs/seaweedfs) serves an S3 API and holds attachment ciphertext
only. It has no published port and its network is shared with the app and `migrate` alone. It has two
identities: `clinic-setup` (`OBJECT_STORE_SETUP_SECRET`, given to `migrate`) may only create the
bucket, and `clinic-app` (`OBJECT_STORE_APP_SECRET`) may only put and get objects. After changing a
secret in `.env`, run `docker compose up -d` so that every service gets it.

SeaweedFS has recent critical advisories with no fixed version listed. Read the comment at the top of
[scripts/object-store.sh](scripts/object-store.sh) before changing how it starts or which image it
uses, and keep `ObjectStoreExposureTest` passing.

## Monitoring

- Grafana, <http://localhost:3000> (`GRAFANA_PORT`): sign in as `admin` with `GRAFANA_ADMIN_PASSWORD`
  from `.env`, then open the dashboard **Secure Clinic API**: request rate by route and status, share
  of 4xx and 5xx, and latency (p50, p95). The password is set when the `grafana_data` volume is first
  created; later changes in `.env` do not change it.
- Prometheus scrapes the app's management port 9091 every 15 seconds. Neither port is published.
  Request labels hold route templates such as `/api/notes/{id}`, never ids.
- `http://localhost:8080/healthz` answers the status only.

## Back up and restore

Everything needed: the database, the object store, the clinical keys (kept apart from both), the audit
head, and the Keycloak users. **Back up the database first, then the object store.** Objects are never
deleted, so a store backup taken afterwards has every file the database backup names.

```bash
export MSYS_NO_PATHCONV=1   # Git Bash only
mkdir -p backup
docker compose exec -T db sh -c 'pg_dump -U "$POSTGRES_USER" -Fc -f /tmp/clinic.dump "$POSTGRES_DB"'
docker compose cp db:/tmp/clinic.dump backup/clinic.dump
docker compose exec -T db rm /tmp/clinic.dump
docker compose stop app object-store
docker compose run --rm --no-deps -v "./backup:/backup" --entrypoint tar object-store \
  -czf /backup/object-data.tgz -C /data .
docker compose up -d --wait
```

To restore, stop the app and the store, load the database dump, replace the store's files and follow
[Restore](#restore) for keys and the audit head. Both commands **overwrite current data**:

```bash
export MSYS_NO_PATHCONV=1   # Git Bash only
docker compose stop app object-store
docker compose cp backup/clinic.dump db:/tmp/clinic.dump
docker compose exec -T db sh -c 'pg_restore -U "$POSTGRES_USER" -d "$POSTGRES_DB" --clean --if-exists /tmp/clinic.dump'
docker compose exec -T db rm /tmp/clinic.dump
docker compose run --rm --no-deps -v "./backup:/backup" --entrypoint sh object-store \
  -c 'find /data -mindepth 1 -delete && tar -xzf /backup/object-data.tgz -C /data'
docker compose up -d --wait
```

The backup folder holds patient data in encrypted form plus ids and timestamps. `backup/` is ignored
by Git.

## Run tests

With JDK 21 and Docker running (the tests start a real PostgreSQL, Keycloak, SeaweedFS, Prometheus and
Grafana):

```bash
./mvnw verify
```

On Windows, use `.\mvnw.cmd verify`.

Coverage is checked in `verify`: the build fails below 80% line coverage (JaCoCo). The report is
`target/site/jacoco/index.html`.

## Releases

The version in `pom.xml` is 1.1.0. Each release is published as `ghcr.io/gagankashyap2/secure-clinic-app` with a signed tag, an SBOM, a
signature and an SBOM attestation. See [SECURITY.md](SECURITY.md#verify-a-release) to verify them,
the [changelog](CHANGELOG.md) for what changed, and the [rollback runbook](docs/runbook-rollback.md).
CI also runs a ZAP baseline scan of the unauthenticated surface; accepted alerts are listed with
reasons in `.zap/rules.tsv`.

### Upgrade from 1.0.0 to 1.1.0

The schema is unchanged: there is no migration and there are no new variables. The compose file builds
the app from source, so update the source to the `v1.1.0` tag and rebuild: `docker compose up -d --build`
(a plain `up -d` can keep running the image built from 1.0.0). To run the published image instead, pin
its digest from the 1.1.0 release notes with the override in the
[rollback runbook](docs/runbook-rollback.md). Smoke test `/healthz` and a signed-in
`GET /api/bookings`. Rolling back to 1.0.0 by digest still works (see the
[drill](docs/incidents/drill-2026-12-10.md)); 1.1.0 adds no schema, so the old image runs against the
same database.

## Architecture

[docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) shows the target design.

## Security

This project uses synthetic data only and is not for real patients. Never commit secrets or
`.env` files. See [SECURITY.md](SECURITY.md).

## License

[MIT](LICENSE)
