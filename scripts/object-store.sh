#!/bin/sh
# Starts SeaweedFS as the attachment store, with two identities taken from the environment:
# clinic-setup may only create the bucket (the one-shot migrate step), and clinic-app may only put and get
# objects in it. Neither can delete.
#
# Only the S3 port is meant to be used. Master, volume and filer listen on loopback, which matters because
# they do not authenticate. The S3 gateway's gRPC port refuses remote callers as long as no signing key is
# configured. Do NOT configure jwt.filer_signing.key, an SSE-S3 key, an IAM config, the IAM API, STS, SFTP,
# an admin server or workers, and do not use "weed mini": several SeaweedFS advisories without a fixed
# version (GHSA-25hp-4mw7-9c75, GHSA-p983-2j86-34vj among them) sit behind those. See docs/threat-model.md.
set -eu

for name in OBJECT_STORE_SETUP_SECRET OBJECT_STORE_APP_SECRET; do
  eval "value=\${$name:-}"
  # Also keeps the values from breaking out of the JSON below.
  case $value in
    *[!A-Za-z0-9_-]*) echo "$name may hold only letters, digits, - and _" >&2; exit 1 ;;
  esac
  if [ "${#value}" -lt 16 ]; then
    echo "$name must be set, with at least 16 characters" >&2
    exit 1
  fi
done

config=/tmp/s3.json
# A restart finds the last start's file, which belongs to seaweed. With fs.protected_regular (Ubuntu's
# default) not even root may rewrite it in /tmp, so it is removed first.
rm -f "$config"
umask 077
cat > "$config" <<JSON
{
  "identities": [
    {
      "name": "clinic-setup",
      "credentials": [{"accessKey": "clinic-setup", "secretKey": "$OBJECT_STORE_SETUP_SECRET"}],
      "policyNames": ["create-bucket"]
    },
    {
      "name": "clinic-app",
      "credentials": [{"accessKey": "clinic-app", "secretKey": "$OBJECT_STORE_APP_SECRET"}],
      "policyNames": ["put-and-get"]
    }
  ],
  "policies": [
    {
      "name": "create-bucket",
      "content": "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"s3:CreateBucket\",\"Resource\":\"arn:aws:s3:::clinic-attachments\"}]}"
    },
    {
      "name": "put-and-get",
      "content": "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":[\"s3:PutObject\",\"s3:GetObject\"],\"Resource\":\"arn:aws:s3:::clinic-attachments/*\"}]}"
    }
  ]
}
JSON
# The image's entry point drops from root to this user before starting the server.
chown seaweed:seaweed "$config"

exec /entrypoint.sh server \
  -ip=127.0.0.1 -ip.bind=127.0.0.1 \
  -filer \
  -s3 -s3.ip.bind=0.0.0.0 -s3.config="$config" \
  -s3.iam=false -s3.autoCreateBucket=false \
  -s3.port.iceberg=0 -s3.port.lance=0 \
  -volume.preStopSeconds=0 \
  -master.telemetry=false
