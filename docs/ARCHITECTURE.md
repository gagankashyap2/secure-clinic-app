# Architecture

```mermaid
flowchart TB
  subgraph Clients["API clients (v1 is API only)"]
    P[Patient]:::c
    D[Doctor]:::c
    A[Admin]:::c
  end
  KC["Keycloak (OIDC)<br/>roles, lockout, no admin impersonation"]:::sec
  subgraph API["Secure Clinic API - Spring Boot 4.x, Java 21"]
    C1["1 REST controllers<br/>validation, RFC 9457 errors, idempotency keys"]
    C2["2 Security<br/>JWT check, roles, consent check, deny by default"]:::sec
    S["3 Services<br/>Appointments | Clinical records | Consent | Users | Audit"]
    CR["4 Crypto<br/>AES-256-GCM per-record DEK, wrapped by versioned KEK (KeyProvider)"]:::sec
    PE["5 Persistence<br/>JPA, Flyway, S3 client - ciphertext only"]
  end
  PG[("PostgreSQL<br/>ciphertext + wrapped DEK<br/>audit_log insert/select only")]
  S3[("SeaweedFS (S3)<br/>encrypted attachments<br/>private network")]
  AN["Chain-head anchor<br/>(outside the DB)"]:::sec
  OBS["Actuator -> Prometheus -> Grafana<br/>(internal network only)"]
  P & D & A -->|"HTTPS + Bearer JWT"| C1
  P & D & A -.->|"sign in (code + PKCE)"| KC
  KC -.->|"JWKS"| C2
  C1 --> C2 --> S --> CR --> PE
  PE -->|"JDBC, least privilege"| PG
  PE -->|"S3, ciphertext only"| S3
  PE -->|"head hash"| AN
  API -.->|metrics| OBS
  classDef sec stroke:#d97706,stroke-width:2px;
```

```mermaid
flowchart LR
  F[Feature branch] --> PR[Pull request] --> CK["Required checks<br/>build+tests, 80% coverage,<br/>CodeQL, Trivy, SBOM"]:::sec --> M["main (protected)"] --> R["Release tag vX.Y.Z<br/>signed image on GHCR"] --> DP["Deploy (compose)<br/>smoke test"]
  DP -. "rollback: redeploy previous image tag" .-> R
  classDef sec stroke:#d97706,stroke-width:2px;
```
