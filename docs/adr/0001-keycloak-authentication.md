# ADR 0001: Keycloak for authentication

Status: Proposed

## Context
The app needs login, roles and token issuance. Writing password and session handling ourselves is a large security risk.

## Decision
Use Keycloak as the OpenID Connect provider. The API is a Spring Security OAuth2 resource server that validates JWT signature, issuer, audience and expiry. Realm roles `PATIENT`, `DOCTOR` and `ADMIN` map to Spring authorities. A future UI uses the authorization code flow with PKCE.

Consent and record ownership are stored in the application database, not in tokens, so that revocation is immediate.

## Consequences
- No passwords in our database or code
- One more container to run and configure
- The committed realm export must contain no secrets or credentials
- Role changes and disabled accounts apply only when the current access token expires

## Rejected
- Own username and password login: more risk, nothing gained
- Hosted identity provider: breaks the local `docker compose up` goal
