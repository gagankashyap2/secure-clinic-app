# Phase 8: Reminders and audit export (US-16)

Gate: merged by pull request, CI green, migrations backward compatible with v1.0.0.

## Appointment reminders
- In-app only, computed on read. No scheduler, no table, no email (needs an outside mail service: out of scope).
- Patient and doctor: `GET /api/reminders?hours=24` (default 24, at most 72).
- Lists the caller's own ACCEPTED appointments starting in the window: id, start, end. No names, reasons or notes.
- Caller id always comes from the token. No id parameter.
- Admin: 403.

## Audit export
- Admin only: `GET /api/admin/audit/export?from&to` (ISO instants, both required), CSV.
- Rows: allowed and denied entries, columns sequence, time, actor id, role, action, outcome, patient id, target id, correlation id, code, occurrences, previous hash, hash (hex). So the chain can be rechecked offline.
- Never exported: clinical text, reasons, names, request paths. Patients get no export.
- Bounds: range at most 31 days, 5,000 rows. Over either: 422, never truncated silently.
- The export is audited (`AUDIT_EXPORT`). The entry is written before data is sent; audit or head failure: 503, no data.
- CSV: any cell starting with `=`, `+`, `-`, `@`, tab or CR gets a leading `'`; quotes, commas and newlines escaped. Headers: `text/csv`, `attachment`, `nosniff`, `no-store`.

## Database
No V5. No new table or grant: runtime already has SELECT on `audit_log`. `AUDIT_EXPORT` fits `varchar(32)`. v1.0.0 runs unchanged against this schema.

## Risks and tests
|Risk|Test|Removed control|
|-|-|-|
|Reminder to wrong user|two patients, two doctors: each sees only own|owner filter|
|Clinical detail in reminder|response keys exactly the allowed set; note and reason markers absent|field whitelist|
|Admin reads reminders|403 and denial entry|role rule|
|Formula injection|entry with `=cmd` in `code` exports with `'` prefix|escaper|
|Denied paths/text leaked|export of denials has no path; marker text absent|column whitelist|
|Non-admin export|patient, doctor 403; denial recorded|role rule|
|Unbounded export|32 days 422; 5,001 rows 422|range and cap|
|Export unaudited|entry exists, and audit failure gives 503 without body|audit write|


## Decisions to approve
1. Reminders in-app, computed on read, no email? Yes.
2. 24 hour default, 72 maximum? Yes.
3. Admin export only, patients excluded? Yes.
4. CSV with `'` escaping over JSON? Yes.
5. Required range, 31 days, 5,000 rows, 422 on excess? Yes.
6. Export audited, fail closed? Yes.
7. No migration? Yes.
No installs.
