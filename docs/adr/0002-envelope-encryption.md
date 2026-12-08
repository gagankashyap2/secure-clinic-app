# ADR 0002: Envelope encryption for clinical data

Status: Accepted

## Context
A stolen database or backup must not reveal clinical content, and keys must be rotatable without re-encrypting all data.

## Decision
- Encrypt each record or file with its own data key (DEK) using AES-256-GCM and a random 96-bit nonce
- Wrap each DEK with a key-encryption key (KEK) and store the wrapped DEK and KEK version beside the ciphertext
- Bind patient ID and record ID as additional authenticated data
- Access the KEK only through a `KeyProvider` interface. v1 reads versioned KEKs from the environment; Vault Transit or a cloud KMS can replace it later
- Rotation adds a KEK version and re-wraps DEKs; data ciphertext is unchanged

## Consequences
- Encrypted fields cannot be searched or sorted in SQL
- Old KEK versions must stay available until every DEK is re-wrapped
- Losing the KEK loses the data
- Re-wrapping does not help if a DEK itself has leaked

## Rejected
- Disk or database-level encryption only: does not protect against database access
- One application key for all data: rotation means re-encrypting everything
