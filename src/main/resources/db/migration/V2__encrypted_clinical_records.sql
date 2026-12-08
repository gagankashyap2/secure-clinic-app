create table notes (
    id uuid primary key,
    patient_id uuid not null,
    doctor_id uuid not null,
    appointment_id uuid not null references booking(id),
    idempotency_key uuid not null,
    created_at timestamptz not null,
    key_version integer not null check (key_version > 0),
    wrapped_dek_nonce bytea not null,
    wrapped_dek_ciphertext bytea not null,
    content_nonce bytea not null,
    content_ciphertext bytea not null,
    constraint notes_idempotency_key unique (doctor_id, idempotency_key)
);

create index notes_patient_created on notes (patient_id, created_at desc, id);

create table prescriptions (
    id uuid primary key,
    patient_id uuid not null,
    doctor_id uuid not null,
    appointment_id uuid not null references booking(id),
    idempotency_key uuid not null,
    created_at timestamptz not null,
    key_version integer not null check (key_version > 0),
    wrapped_dek_nonce bytea not null,
    wrapped_dek_ciphertext bytea not null,
    medication_nonce bytea not null,
    medication_ciphertext bytea not null,
    dose_nonce bytea not null,
    dose_ciphertext bytea not null,
    instructions_nonce bytea not null,
    instructions_ciphertext bytea not null,
    constraint prescriptions_idempotency_key unique (doctor_id, idempotency_key)
);

create index prescriptions_patient_created on prescriptions (patient_id, created_at desc, id);

-- One row per key-encryption key version: a known text wrapped by that key, checked at startup.
create table clinical_key_check (
    key_version integer primary key check (key_version > 0),
    nonce bytea not null,
    ciphertext bytea not null
);
