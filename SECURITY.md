# Security policy

This is a portfolio project. It uses synthetic data only and is not for real patients.

## Supported versions
Only the v1.0.x line and `main` receive fixes.

## Verify a release
Each release has a signed annotated tag, an image on GitHub Container Registry (no `latest` tag), a
CycloneDX SBOM, and a keyless cosign signature and SBOM attestation. Take the image digest from the
release notes, then check, with [cosign](https://github.com/sigstore/cosign) installed:

```bash
git tag -v v1.0.0   # needs the maintainer's signing key in your keyring

IMAGE=ghcr.io/gagankashyap2/secure-clinic-app@sha256:<digest from the release notes>
IDENTITY='^https://github.com/gagankashyap2/secure-clinic-app/.github/workflows/release.yml@refs/tags/v[0-9]+\.[0-9]+\.[0-9]+$'
ISSUER=https://token.actions.githubusercontent.com

cosign verify "$IMAGE" --certificate-identity-regexp "$IDENTITY" --certificate-oidc-issuer "$ISSUER"
cosign verify-attestation --type cyclonedx "$IMAGE" \
  --certificate-identity-regexp "$IDENTITY" --certificate-oidc-issuer "$ISSUER"
```

Both commands must succeed. A signature from any other workflow, branch or issuer is a failure.

## Reporting a vulnerability
Use GitHub's private reporting: **Security** tab, then **Report a vulnerability**.
Do not open a public issue for a vulnerability, and do not include real personal data
or secrets in any report.

If the private reporting button is not available, open an issue that only asks for a
private contact channel, with no details of the problem.

See the [threat model](docs/threat-model.md) for known and accepted risks.
