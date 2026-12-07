# Secure Clinic App

[![CI](https://github.com/gagankashyap2/secure-clinic-app/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/gagankashyap2/secure-clinic-app/actions/workflows/ci.yml)

A clinic API for patient, doctor and admin roles, being built; currently in Phase 1 (foundation).
See the [plan](docs/PLAN.md).

## Quick start

You need Docker. Copy the example environment file, then start the stack.

```bash
cp .env.example .env
docker compose up
```

In PowerShell, use `Copy-Item .env.example .env` for the copy step.

Check the app at <http://localhost:8080/actuator/health>.

PostgreSQL starts with the stack, but the app does not use it yet.

## Run tests

With JDK 21:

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
