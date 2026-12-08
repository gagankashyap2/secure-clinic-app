# AGENTS.md

Instructions for AI coding agents and human contributors.

## Purpose
Secure Clinic App is a role-based clinic platform (patient, doctor, admin) with encrypted
clinical records, patient-controlled consent and a tamper-evident audit log.

## Stack
- Java 21, Spring Boot 4.x
- Maven through the Maven Wrapper (`mvnw`); do not rely on a system Maven

## Data and secrets
- All data is synthetic. Never add real personal data, anywhere, including tests and logs.
- Never commit secrets, keys, tokens or `.env` files. Use obvious placeholders in examples.

## Git workflow
- Never push to `main`. Work on a short-lived branch and open a pull request.
- Keep pull requests small, with one purpose each.
- Use Conventional Commits (`feat:`, `fix:`, `docs:`, `test:`, `chore:`).
- Never force-push to `main`.
- Fix failing checks. Never skip or disable them.

## Security-critical code
Authentication, authorization, encryption, consent and audit code must have:
- tests, including denial and failure cases
- a separate review before merge

## Build and test
Run from the repository root (use `.\mvnw.cmd` on Windows).
- `./mvnw verify`: compile, test and package; needs Docker running
- `./mvnw spring-boot:run`: start the app; health is at `/actuator/health`. First migrate a reachable
  PostgreSQL database: `./mvnw spring-boot:run -Dspring-boot.run.arguments=migrate` with
  `SPRING_DATASOURCE_URL`, `DB_OWNER_USERNAME`, `DB_OWNER_PASSWORD` (a user that may create roles,
  tables and the `btree_gist` extension) and `DB_RUNTIME_PASSWORD` set. Then start the app with
  `SPRING_DATASOURCE_USERNAME=clinic_runtime` and that password as `SPRING_DATASOURCE_PASSWORD`; it
  refuses an owner or superuser connection. The audit head file defaults to `data/audit/head`. The
  compose database publishes no port to the host.
