#!/usr/bin/env bash
# Completes .env (adds missing keys, replaces change-me placeholders with random values, leaves every
# other value alone), starts the stack and adds demo users. Safe to run again on an existing install:
# the stack's one-shot migrate step upgrades the database before the app starts.
set -euo pipefail
cd "$(dirname "$0")/.."

random_secret() {
  head -c 24 /dev/urandom | base64 | tr '+/' '-_'
}

random_clinical_keyring() {
  printf '{"1":"%s"}' "$(head -c 32 /dev/urandom | base64 | tr -d '\n')"
}

complete_env() {
  local line cr key
  while IFS= read -r line || [ -n "$line" ]; do
    cr=
    if [[ $line == *$'\r' ]]; then
      cr=$'\r'
      line=${line%$'\r'}
    fi
    if [[ $line =~ ^CLINICAL_KEK_KEYS_JSON=change-me[[:space:]]*$ ]]; then
      line="CLINICAL_KEK_KEYS_JSON=$(random_clinical_keyring)"
    elif [[ $line =~ ^([A-Za-z_][A-Za-z0-9_]*)=change-me[[:space:]]*$ ]]; then
      line="${BASH_REMATCH[1]}=$(random_secret)"
    fi
    printf '%s%s\n' "$line" "$cr"
  done < .env
  while IFS= read -r line || [ -n "$line" ]; do
    line=${line%$'\r'}
    [[ $line =~ ^([A-Za-z_][A-Za-z0-9_]*)= ]] || continue
    key=${BASH_REMATCH[1]}
    if grep -q "^$key=" .env; then
      continue
    fi
    if [[ $key == CLINICAL_KEK_KEYS_JSON && $line == "$key=change-me" ]]; then
      line="$key=$(random_clinical_keyring)"
    elif [[ $line == "$key=change-me" ]]; then
      line="$key=$(random_secret)"
    fi
    printf '%s\n' "$line"
  done < .env.example
}

umask 077
[ -f .env ] || cp .env.example .env
# The .env.* name keeps the temporary file out of Git and the image.
completed=$(mktemp .env.XXXXXX)
trap 'rm -f "$completed"' EXIT
complete_env > "$completed"
cat "$completed" > .env

if ! docker compose up -d --build --wait; then
  echo "The stack did not start. If the migrate step failed, see: docker compose logs migrate" >&2
  exit 1
fi

export MSYS_NO_PATHCONV=1 # keep Git Bash from rewriting container paths
docker compose cp scripts/demo-users.sh keycloak:/tmp/demo-users.sh
docker compose exec -T keycloak bash /tmp/demo-users.sh
echo "Ready. Demo users: demo-patient, demo-doctor, demo-admin. Their passwords are in .env."
echo "Dashboard: Grafana on this machine (GRAFANA_PORT, default 3000), user admin, GRAFANA_ADMIN_PASSWORD in .env."
