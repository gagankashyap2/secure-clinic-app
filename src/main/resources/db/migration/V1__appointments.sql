create extension if not exists btree_gist;

create table slot (
    id uuid primary key,
    doctor_id uuid not null,
    starts_at timestamptz not null,
    ends_at timestamptz not null,
    status varchar(16) not null check (status in ('OPEN', 'REMOVED')),
    check (ends_at > starts_at),
    -- One doctor's open slots never overlap. Ranges exclude their end, so adjacent slots are allowed.
    constraint slot_no_overlap exclude using gist (doctor_id with =, tstzrange(starts_at, ends_at) with &&)
        where (status = 'OPEN')
);

create table booking (
    id uuid primary key,
    slot_id uuid not null references slot,
    patient_id uuid not null,
    status varchar(16) not null check (status in ('REQUESTED', 'ACCEPTED', 'REFUSED', 'CANCELLED')),
    version bigint not null,
    idempotency_key uuid not null,
    constraint booking_idempotency_key unique (patient_id, idempotency_key)
);

-- No double booking.
create unique index booking_one_active_per_slot on booking (slot_id) where status in ('REQUESTED', 'ACCEPTED');
