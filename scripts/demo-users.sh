#!/usr/bin/env bash
# Runs inside the Keycloak container, called by setup.sh and setup.ps1. Safe to run again.
# Local demo only: it also enables the password grant, which the committed realm leaves off.
set -euo pipefail

# The passwords are placed inside JSON below, so refuse anything that could break out of a string.
for name in DEMO_PATIENT_PASSWORD DEMO_DOCTOR_PASSWORD DEMO_ADMIN_PASSWORD; do
  value=${!name:?missing in .env}
  if [[ $value == *[\"\'\\]* || $value =~ [[:cntrl:]] ]]; then
    echo "$name must not contain quotes, backslashes or control characters." >&2
    exit 1
  fi
done

config=/tmp/kcadm.config
trap 'rm -f "$config"' EXIT

kcadm() {
  /opt/keycloak/bin/kcadm.sh "$@" --config "$config"
}

KC_CLI_PASSWORD="$KC_BOOTSTRAP_ADMIN_PASSWORD" kcadm config credentials \
  --server http://localhost:8080 --realm master --user "$KC_BOOTSTRAP_ADMIN_USERNAME"

client=$(kcadm get clients -r clinic -q clientId=clinic-demo --fields id --format csv --noquotes)
kcadm update "clients/$client" -r clinic -s directAccessGrantsEnabled=true

# Arguments: username, role, password. The password goes through stdin, not the command line.
demo_user() {
  local existing
  existing=$(kcadm get users -r clinic -q username="$1" -q exact=true --fields id --format csv --noquotes)
  if [ -z "$existing" ]; then
    kcadm create users -r clinic -f - <<JSON
{"username": "$1", "email": "$1@example.test", "firstName": "Demo", "lastName": "$2", "enabled": true,
 "credentials": [{"type": "password", "value": "$3", "temporary": false}]}
JSON
  fi
  kcadm add-roles -r clinic --uusername "$1" --rolename "$2"
}

demo_user demo-patient PATIENT "$DEMO_PATIENT_PASSWORD"
demo_user demo-doctor DOCTOR "$DEMO_DOCTOR_PASSWORD"
demo_user demo-admin ADMIN "$DEMO_ADMIN_PASSWORD"
