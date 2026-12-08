# Phase 2: Identity and roles

## Goal
Keycloak sign-in, deny-by-default roles. Gate: wrong-role 403 tests pass.

## Decisions
- Keycloak 26.8.2 in compose. Committed realm has no passwords or secrets; `.env` placeholders supply service client secret and bootstrap admin password.
- Setup script generates `.env`, starts compose, creates synthetic `example.test` logins.
- Issuer is the host URL; JWKS fetched over the compose network; audience `clinic-api` enforced.
- Brute-force protection on; access tokens last 5 minutes.
- Only setup script or tests enable the password grant.
- Service account gets minimum realm-management roles (start with `manage-users`), never `impersonation`.

## Endpoints
Only `/actuator/health` is anonymous.
- `GET /api/me`: PATIENT, DOCTOR, ADMIN
- ADMIN only: `POST /api/admin/users`, `PUT /api/admin/users/{id}/enabled`, `PUT /api/admin/users/{id}/role`

No password, email, MFA or impersonation endpoints. Admins cannot modify themselves; service accounts cannot be targeted. Creation returns a random one-time password once, never logged, with forced change; partial failure deletes the user.

## Acceptance tests
US-01:
- Missing or invalid token: 401
- Wrong issuer, wrong audience, expired: three 401 tests, locally signed
- Wrong role: 403 matrix over every endpoint
- Lockout: after repeated failures, correct password is refused

US-02:
- Admin only: patient and doctor get 403, anonymous 401
- Disabled: password and refresh grants fail; token lifetime is 300 seconds
- No reset/impersonation/console: routes absent; self-change refused; app admin gets 403 from Keycloak Admin API
- One-time password: login blocked until changed; password absent from logs
- Least privilege: service account roles match exactly
- Auditing: deferred to Phase 5; no test now

## Build order
1. `pom.xml`
2. `keycloak/clinic-realm.json`
3. `docker-compose.yml`, `.env.example`
4. `scripts/setup.ps1`, `scripts/setup.sh`
5. `application.properties`
6. `security/SecurityConfig`, role converter
7. `user/MeController`
8. `user/KeycloakUserClient`, `AdminUserService`, `AdminUserController`
9. Tests; update `HealthEndpointTest` (other actuator paths become 401)
10. `README.md`

## Test strategy
Testcontainers runs real Keycloak with the committed realm and test-only secrets. Confirm tokens carry `sub` and audience.

## Out of scope
UI, self-registration, user listing or deletion, ownership/consent, auditing, production TLS and Keycloak database.

## Accepted risks
- Disable and role changes lag until token expiry (plus 60-second clock skew).
- Stolen service secret permits account takeover.
- Admins see new users' one-time passwords and can create accounts they control.
- Admins can disable or demote other admins.
- Local HTTP, development-mode Keycloak.
- Changes unaudited until Phase 5.
- Lockout can be abused to block users.
