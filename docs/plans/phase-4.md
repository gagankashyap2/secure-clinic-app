# Phase 4: Clinical records

Gate: old records decrypt after rotation; log test passes.

## Reuse `feat/clinical-records`
Port onto `main` after the revert, without summarizer changes.
- Keep: schema, endpoints, field encryption, safe JSON parsing, redacted `toString`, key setup, tests.
- Change as below. Restore `logging.level.org.apache.coyote.http11=INFO`.

## Encryption (ADR 0002)
- One DEK per record; AES-256-GCM; fresh random 96-bit nonce per encryption. Records are immutable.
- Field AAD: type, record id, patient id, field name.
- DEK-wrap AAD: type, record id, patient id, key version.
- Rotation changes only wrapped DEK, nonce and version. Sound: a changed version fails unwrap; fields stay bound.
- `KeyProvider` wraps/unwraps; v1 takes versioned KEKs from environment only.
- Startup fails if a used KEK is missing or fails its stored check value.

## Access
- Doctors create notes/prescriptions; patients list and read their own. Admin: 403.
- Writes need a matching ACCEPTED booking, share-locked until commit.
- Another patient's record: 404, like missing.
- POST needs `Idempotency-Key`; replay returns original, changed body 422.
- Errors are constant text. Logs carry no ids, bodies or keys.

## Rotation
Admin endpoint re-wraps both tables in batches, skips and counts bad rows, returns counts only.

## Tests
|Checkbox|Test|Removed control|
|-|-|-|
|06 accepted|wrong booking denied; concurrent cancel wins|status/owner check; lock|
|06 encrypted|stored columns hold no plaintext|field encryption|
|06 moved|each layer rejects wrong record/patient; swapped fields fail|each AAD part|
|06 logs|real server, Coyote DEBUG, web TRACE, bare-word broken JSON|Coyote line; safe parsing|
|06 logs|both types: every DTO `toString`|each redaction|
|07 old|rotate both; new KEK alone reads; field bytes unchanged|either rotation; re-wrap only|
|07 new|both types store active version|active-version selection|
|08 own|others' records: 404, unlisted|patient filter|

Also: changed version fails even with identical keys; nonces unique; admin 403; clean error bodies; bad row skipped; bad KEK stops startup; replay stores one row.

## README
Add setup, rotation, restore. **Losing the KEK makes records permanently unreadable.** Back it up apart from the database; keep old KEKs while backups need them.

## Risks
Doctor id and timestamps are unauthenticated. One bad row fails its list. Re-wrapping cannot fix a leaked DEK.

## Decisions to approve
1. Write window? Slot start until 24 hours after end.
2. Require `Idempotency-Key`? Yes.
3. Rotation trigger? Admin endpoint.
4. Bad KEK stops startup? Yes.
5. Encrypted fields? Note, medication, dose, instructions.
