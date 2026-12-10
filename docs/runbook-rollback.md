# Runbook: roll back to v1.0.0

Rehearsed on 2026-12-10, see [the drill note](incidents/drill-2026-12-10.md). Rollback took 22 seconds.

**Rule:** roll back the image only. The schema stays; never undo a migration. Fix forward afterwards.

## Steps
1. Note the time and who decided. Start the incident note (template below).
2. Get the digest of the last good release:
   `gh release download v1.0.0 -p image-digest.txt -O -` prints `sha256:...`.
   Verify it as in [SECURITY.md](../SECURITY.md#verify-a-release).
3. Write `rollback.override.yml` next to `docker-compose.yml`:
   ```yaml
   services:
     app:
       image: ghcr.io/gagankashyap2/secure-clinic-app@sha256:<digest>
   ```
4. Stop the bad app, then start the good one. `--no-deps` stops the migrate step from running:
   ```
   docker compose stop app
   docker compose -f docker-compose.yml -f rollback.override.yml up -d --no-build --no-deps --wait app
   ```
   Expected: `Container ...-app-1 Healthy`.
5. Smoke test: `GET /healthz` gives 200, and a signed-in `GET /api/bookings` as `demo-patient` gives 200
   (token request in the README). `/healthz` alone is not enough: it was 200 during the drill's bug.
6. Confirm the schema is unchanged. Run this (bash) before and after; both lines must be identical:
   ```
   docker compose exec -T db sh -c 'psql -U "$POSTGRES_USER" -d "$POSTGRES_DB" -tA' <<< "select count(*), max(installed_rank), md5(string_agg(coalesce(checksum,0)::text, ',' order by installed_rank)) from flyway_schema_history where success;"
   ```
7. Open a fix pull request. Release it as a new patch version. Do not move or reuse a tag.

## Done when
Both smoke checks pass, the schema line matches, and the incident note is filed in `docs/incidents/`.

## Incident note template
- **Date, who:**
- **What users saw:**
- **Bad version, good version (digest):**
- **Timeline:** detected, decided, rolled back, smoke passed.
- **Schema check:** before and after lines.
- **Cause:**
- **Forward fix:** pull request, test that would have caught it, version.
- **Follow-ups:**
