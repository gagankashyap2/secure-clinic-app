# Secure Clinic App

[![CI](https://github.com/gagankashyap2/secure-clinic-app/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/gagankashyap2/secure-clinic-app/actions/workflows/ci.yml)

A clinic API for patient, doctor and admin roles, being built. Identity and roles (Phase 2) and
appointments (Phase 3) are built: Keycloak sign-in, deny-by-default role rules, admin user
management, appointment slots and bookings. Clinical records, consent and the audit log are not
built yet, so nothing is audited. See the [plan](docs/PLAN.md).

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
the local Keycloak users.

Check the app at <http://localhost:8080/actuator/health>, the only endpoint open without a token.
Keycloak is at <http://localhost:8081>. Both listen on this machine only, over plain HTTP, with
Keycloak in development mode. This setup is not for deployment.

The app stores slots and bookings in PostgreSQL and creates the tables with Flyway at start. The
database keeps its data in a Docker volume, which remembers the password it was first created with:
if `.env` is recreated later, the app can no longer sign in to the old database.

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

### Note summaries (evaluation only)

> **Synthetic data only. Never send real patient or personal data.** The summaries come from
> NVIDIA's trial API, which is for evaluation and not for production. NVIDIA logs prompts and
> outputs and may train on them. Do not commit or redistribute generated text.

`POST /api/notes/summary` (doctor only) takes `note`, at most 4,000 characters, and returns
`summary`, `flagged` and `unsupported`. Nothing is stored.

The feature is off by default, and the default compose file gives no container your key. To try it,
set `LLM_ENABLED=true` in `.env`, set `NVIDIA_API_KEY` in your shell environment and add the
override file:

```bash
docker compose -f docker-compose.yml -f docker-compose.llm.yml up -d app
```

`docker compose up -d app` without it, or the setup script, removes the key from the app again.

`unsupported` lists numbers and significant words of the summary that are not in the note, and
`flagged` is true if there are any. **Flagged is common**: a harmless rewording, a synonym, a
plural or a changed tense is enough.

The check compares words, not meaning. **It does not detect:**

- omissions, such as a dropped allergy
- a dropped negation ("no fever" becoming "fever")
- swapped values or results
- instructions hidden in the note that make the model omit facts or rearrange the note's own words

An unflagged summary is not verified; a clinician must read the note.

Errors: 400 invalid or too long, 429 over 5 requests a minute or 50 a day for a doctor, 502 the
model failed or did not finish its answer, 503 off, not configured or already running 10 requests.
Every request sent to the model counts toward the quota, **including failed ones**; the counts are
kept in memory by one instance. The 2,000 token budget is checked with an approximation (three
bytes to a token), which long non-Latin notes can exceed; it is not an exact bound.

For local drafting of synthetic test data or documentation, `scripts/nemotron-helper.ps1` takes a
typed `-Topic` and writes to the ignored folder `llm-output/`. It needs `NVIDIA_API_KEY` and
`LLM_MODEL` in the environment and does not run in CI.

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
