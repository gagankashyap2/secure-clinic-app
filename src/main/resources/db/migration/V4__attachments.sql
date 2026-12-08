-- Attached files. The ciphertext is in the object store under the row's id; the row holds what decrypts it.
-- No file name and no hash of the content.
create table attachments (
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
    content_type varchar(32) not null,
    size_bytes integer not null check (size_bytes > 0),
    constraint attachments_idempotency_key unique (doctor_id, idempotency_key)
);

create index attachments_patient_created on attachments (patient_id, created_at desc, id);
