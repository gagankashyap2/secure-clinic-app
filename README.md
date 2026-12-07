# Secure Clinic App

[![CI](https://github.com/gagankashyap2/secure-clinic-app/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/gagankashyap2/secure-clinic-app/actions/workflows/ci.yml)

A clinic API for patient, doctor and admin roles, being built. Identity and roles (Phase 2) are
built: Keycloak sign-in, deny-by-default role rules and admin user management. Appointments,
clinical records, consent and the audit log are not built yet, so user and role changes are not
audited. See the [plan](docs/PLAN.md).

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

PostgreSQL starts with the stack, but the app does not use it yet.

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

## Run tests

With JDK 21 and Docker running (the tests start a real Keycloak):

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
