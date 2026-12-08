-- Consent of a patient for one doctor to read all of their records. Revoking deletes the row.
create table consent (
    patient_id uuid not null,
    doctor_id uuid not null,
    granted_at timestamptz not null,
    primary key (patient_id, doctor_id)
);

-- Emergency reads by an administrator. The reason is encrypted like a clinical record; the audit entry
-- of the read holds a digest of the ciphertext.
create table break_glass (
    id uuid primary key,
    patient_id uuid not null,
    admin_id uuid not null,
    created_at timestamptz not null,
    key_version integer not null check (key_version > 0),
    wrapped_dek_nonce bytea not null,
    wrapped_dek_ciphertext bytea not null,
    reason_nonce bytea not null,
    reason_ciphertext bytea not null
);

create index break_glass_patient_created on break_glass (patient_id, created_at desc, id);

-- Hash-chained and append-only: the application's role may only select and insert.
create table audit_log (
    sequence bigint primary key check (sequence > 0),
    occurred_at timestamptz not null,
    actor_id uuid,
    actor_role varchar(32),
    action varchar(32) not null,
    outcome varchar(16) not null,
    patient_id uuid,
    target_id uuid,
    correlation_id uuid not null,
    code varchar(64),
    occurrences bigint not null check (occurrences > 0),
    previous_hash bytea not null,
    hash bytea not null
);
