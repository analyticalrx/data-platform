-- Patient identity, restricted source-reference mapping, and Refills Due cycle reconciliation.
-- Apply after 2026-11-30-stg-primerx-refills-due.sql and 2026-12-30-refills-due-dashboard.sql.
-- Apply the equivalent tenant-schema statements when onboarding additional tenant schemas.
begin;

create table if not exists control_plane.source_integration_config (
    id bigint generated always as identity primary key,
    integration_key text not null unique check (length(trim(integration_key)) between 1 and 120),
    tenant_id bigint not null references control_plane.tenant_registry(id),
    source_system text not null check (source_system = lower(trim(source_system)) and length(source_system) > 0),
    installation_key text not null check (length(trim(installation_key)) between 1 and 120),
    pharmacy_key text check (pharmacy_key is null or length(trim(pharmacy_key)) > 0),
    patient_numbering_scope text not null default 'PHARMACY'
        check (patient_numbering_scope in ('PHARMACY', 'INSTALLATION')),
    refill_cycle_mapping text not null default 'UNCONFIRMED'
        check (refill_cycle_mapping in (
            'UNCONFIRMED',
            'NREFILL_EQUALS_REFILL_NO',
            'NREFILL_PLUS_ONE_EQUALS_REFILL_NO'
        )),
    store_encrypted_patient_id boolean not null default false,
    status text not null default 'active' check (status in ('active', 'inactive')),
    created_at timestamptz not null default now(),
    updated_at timestamptz not null default now()
);

create unique index if not exists uq_source_integration_config_active_pharmacy
    on control_plane.source_integration_config (tenant_id, source_system, pharmacy_key)
    where status = 'active' and pharmacy_key is not null;

create index if not exists idx_source_integration_config_tenant_system
    on control_plane.source_integration_config (tenant_id, source_system, status);

insert into control_plane.permission_definition (permission_code, display_name, description)
values
    ('refill_queue.read', 'Read refill reconciliation queue',
     'Read pharmacy-scoped refill due and fulfillment reconciliation items without raw source identifiers.'),
    ('patient_identity.review.read', 'Read patient identity review items',
     'Read safe patient identity and source-reference review items within tenant and pharmacy scope.')
on conflict (permission_code) do nothing;

insert into control_plane.role_permission (role_id, permission_id)
select r.id, p.id
from control_plane.role_definition r
join control_plane.permission_definition p on (r.role_code, p.permission_code) in (
    ('OWNER', 'refill_queue.read'),
    ('STORE_MANAGER', 'refill_queue.read'),
    ('PHARMACIST', 'refill_queue.read'),
    ('TECHNICIAN', 'refill_queue.read'),
    ('COMPLIANCE_ADMIN', 'patient_identity.review.read'),
    ('STORE_MANAGER', 'patient_identity.review.read'),
    ('PHARMACIST', 'patient_identity.review.read')
)
on conflict (role_id, permission_id) do nothing;

do $$
begin
    if not exists (
        select 1 from pg_constraint con
        join pg_class c on c.oid = con.conrelid
        join pg_namespace n on n.oid = c.relnamespace
        where n.nspname = 'tenant_analyticalrx_dev'
          and c.relname = 'pharmacy'
          and con.conname = 'uq_pharmacy_id_tenant'
    ) then
        alter table tenant_analyticalrx_dev.pharmacy
            add constraint uq_pharmacy_id_tenant unique (id, tenant_id);
    end if;

    if not exists (
        select 1 from pg_constraint con
        join pg_class c on c.oid = con.conrelid
        join pg_namespace n on n.oid = c.relnamespace
        where n.nspname = 'tenant_analyticalrx_dev'
          and c.relname = 'raw_payload_archive'
          and con.conname = 'uq_raw_payload_archive_id_tenant'
    ) then
        alter table tenant_analyticalrx_dev.raw_payload_archive
            add constraint uq_raw_payload_archive_id_tenant unique (id, tenant_id);
    end if;

    if not exists (
        select 1 from pg_constraint con
        join pg_class c on c.oid = con.conrelid
        join pg_namespace n on n.oid = c.relnamespace
        where n.nspname = 'tenant_analyticalrx_dev'
          and c.relname = 'ingestion_event'
          and con.conname = 'uq_ingestion_event_id_tenant'
    ) then
        alter table tenant_analyticalrx_dev.ingestion_event
            add constraint uq_ingestion_event_id_tenant unique (id, tenant_id);
    end if;

    if not exists (
        select 1 from pg_constraint con
        join pg_class c on c.oid = con.conrelid
        join pg_namespace n on n.oid = c.relnamespace
        where n.nspname = 'tenant_analyticalrx_dev'
          and c.relname = 'source_rx_reference'
          and con.conname = 'uq_source_rx_reference_id_tenant'
    ) then
        alter table tenant_analyticalrx_dev.source_rx_reference
            add constraint uq_source_rx_reference_id_tenant unique (id, tenant_id);
    end if;
end
$$;

create table if not exists tenant_analyticalrx_dev.patient (
    id bigint generated always as identity primary key,
    tenant_id bigint not null references tenant_analyticalrx_dev.tenant(id),
    status text not null default 'active' check (status in ('active', 'merged', 'inactive')),
    merged_into_patient_id bigint,
    created_at timestamptz not null default now(),
    updated_at timestamptz not null default now(),
    unique (id, tenant_id),
    check (merged_into_patient_id is null or merged_into_patient_id <> id),
    foreign key (merged_into_patient_id, tenant_id)
        references tenant_analyticalrx_dev.patient(id, tenant_id)
);

create index if not exists idx_patient_tenant_status
    on tenant_analyticalrx_dev.patient (tenant_id, status);

create table if not exists tenant_analyticalrx_dev.patient_source_reference (
    id bigint generated always as identity primary key,
    tenant_id bigint not null references tenant_analyticalrx_dev.tenant(id),
    patient_id bigint not null,
    source_system text not null check (source_system = lower(trim(source_system)) and length(source_system) > 0),
    issuing_scope text not null check (length(trim(issuing_scope)) > 0),
    identifier_type text not null default 'PATIENT_NO' check (identifier_type in ('PATIENT_NO')),
    exact_lookup_token text not null check (exact_lookup_token ~ '^[0-9a-f]{64}$'),
    lookup_key_id text not null check (length(trim(lookup_key_id)) > 0),
    numeric_equivalence_token text check (
        numeric_equivalence_token is null or numeric_equivalence_token ~ '^[0-9a-f]{64}$'
    ),
    encrypted_source_identifier bytea,
    encryption_key_id text,
    status text not null default 'active' check (status in ('active', 'conflict')),
    established_by_source_kind text not null check (established_by_source_kind in ('WEBHOOK', 'REPORT_UPLOAD')),
    established_by_reference_key text not null check (length(trim(established_by_reference_key)) > 0),
    established_by_raw_archive_id bigint,
    established_by_upload_id bigint references control_plane.upload_receipt(upload_id),
    established_by_source_row_number bigint check (
        established_by_source_row_number is null or established_by_source_row_number > 0
    ),
    first_seen_at timestamptz not null default now(),
    last_seen_at timestamptz not null default now(),
    created_at timestamptz not null default now(),
    updated_at timestamptz not null default now(),
    unique (id, tenant_id),
    unique (tenant_id, source_system, issuing_scope, identifier_type, exact_lookup_token),
    foreign key (patient_id, tenant_id)
        references tenant_analyticalrx_dev.patient(id, tenant_id),
    foreign key (established_by_raw_archive_id, tenant_id)
        references tenant_analyticalrx_dev.raw_payload_archive(id, tenant_id),
    check (
        (encrypted_source_identifier is null and encryption_key_id is null)
        or (encrypted_source_identifier is not null and length(trim(encryption_key_id)) > 0)
    ),
    check (
        (established_by_upload_id is null and established_by_source_row_number is null)
        or (established_by_upload_id is not null and established_by_source_row_number is not null)
    )
);

create index if not exists idx_patient_source_ref_patient
    on tenant_analyticalrx_dev.patient_source_reference (tenant_id, patient_id);

create index if not exists idx_patient_source_ref_numeric_equiv
    on tenant_analyticalrx_dev.patient_source_reference (
        tenant_id, source_system, issuing_scope, identifier_type, numeric_equivalence_token
    )
    where numeric_equivalence_token is not null;

create table if not exists tenant_analyticalrx_dev.patient_source_provenance (
    id bigint generated always as identity primary key,
    tenant_id bigint not null references tenant_analyticalrx_dev.tenant(id),
    patient_id bigint not null,
    patient_source_reference_id bigint not null,
    pharmacy_id bigint,
    source_kind text not null check (source_kind in ('WEBHOOK', 'REPORT_UPLOAD')),
    source_reference_key text not null check (length(trim(source_reference_key)) > 0),
    resolution_outcome text not null check (resolution_outcome in ('CREATED', 'MATCHED', 'KEY_ROTATED_MATCH')),
    raw_payload_archive_id bigint,
    upload_id bigint references control_plane.upload_receipt(upload_id),
    source_row_number bigint check (source_row_number is null or source_row_number > 0),
    observed_at timestamptz not null default now(),
    unique (tenant_id, source_kind, source_reference_key),
    foreign key (patient_id, tenant_id)
        references tenant_analyticalrx_dev.patient(id, tenant_id),
    foreign key (patient_source_reference_id, tenant_id)
        references tenant_analyticalrx_dev.patient_source_reference(id, tenant_id),
    foreign key (pharmacy_id, tenant_id)
        references tenant_analyticalrx_dev.pharmacy(id, tenant_id),
    foreign key (raw_payload_archive_id, tenant_id)
        references tenant_analyticalrx_dev.raw_payload_archive(id, tenant_id)
);

create index if not exists idx_patient_source_provenance_patient
    on tenant_analyticalrx_dev.patient_source_provenance (tenant_id, patient_id, observed_at desc);

create table if not exists tenant_analyticalrx_dev.patient_identity_review (
    id bigint generated always as identity primary key,
    tenant_id bigint not null references tenant_analyticalrx_dev.tenant(id),
    pharmacy_id bigint,
    source_system text not null check (source_system = lower(trim(source_system)) and length(source_system) > 0),
    issuing_scope text,
    source_kind text not null check (source_kind in ('WEBHOOK', 'REPORT_UPLOAD')),
    source_reference_key text not null check (length(trim(source_reference_key)) > 0),
    reason_code text not null check (reason_code in (
        'MISSING_IDENTIFIER',
        'INVALID_IDENTIFIER_FORMAT',
        'LEADING_ZERO_AMBIGUITY',
        'CONFLICTING_MAPPING',
        'PRESCRIPTION_PATIENT_CONFLICT',
        'PHARMACY_IDENTIFIER_MISMATCH',
        'AMBIGUOUS_ISSUING_SCOPE',
        'UNVERIFIED_ISSUING_SCOPE'
    )),
    status text not null default 'OPEN' check (status in ('OPEN', 'RESOLVED', 'DISMISSED')),
    exact_lookup_token text check (exact_lookup_token is null or exact_lookup_token ~ '^[0-9a-f]{64}$'),
    candidate_patient_id bigint,
    conflicting_patient_id bigint,
    raw_payload_archive_id bigint,
    upload_id bigint references control_plane.upload_receipt(upload_id),
    source_row_number bigint check (source_row_number is null or source_row_number > 0),
    created_at timestamptz not null default now(),
    updated_at timestamptz not null default now(),
    unique (tenant_id, source_kind, source_reference_key, reason_code),
    foreign key (pharmacy_id, tenant_id)
        references tenant_analyticalrx_dev.pharmacy(id, tenant_id),
    foreign key (candidate_patient_id, tenant_id)
        references tenant_analyticalrx_dev.patient(id, tenant_id),
    foreign key (conflicting_patient_id, tenant_id)
        references tenant_analyticalrx_dev.patient(id, tenant_id),
    foreign key (raw_payload_archive_id, tenant_id)
        references tenant_analyticalrx_dev.raw_payload_archive(id, tenant_id)
);

create index if not exists idx_patient_identity_review_open
    on tenant_analyticalrx_dev.patient_identity_review (tenant_id, status, created_at desc);

alter table tenant_analyticalrx_dev.source_rx_reference
    add column if not exists patient_id bigint;

alter table tenant_analyticalrx_dev.ingestion_event
    add column if not exists patient_id bigint;

alter table tenant_analyticalrx_dev.stg_primerx_refills_due
    add column if not exists patient_id bigint,
    add column if not exists patient_resolution_status text not null default 'NOT_PROVIDED',
    add column if not exists fill_reconciliation_status text not null default 'NOT_PROVIDED';

do $$
begin
    if not exists (
        select 1 from pg_constraint con
        join pg_class c on c.oid = con.conrelid
        join pg_namespace n on n.oid = c.relnamespace
        where n.nspname = 'tenant_analyticalrx_dev'
          and c.relname = 'source_rx_reference'
          and con.conname = 'source_rx_reference_patient_tenant_fkey'
    ) then
        alter table tenant_analyticalrx_dev.source_rx_reference
            add constraint source_rx_reference_patient_tenant_fkey
            foreign key (patient_id, tenant_id)
            references tenant_analyticalrx_dev.patient(id, tenant_id);
    end if;

    if not exists (
        select 1 from pg_constraint con
        join pg_class c on c.oid = con.conrelid
        join pg_namespace n on n.oid = c.relnamespace
        where n.nspname = 'tenant_analyticalrx_dev'
          and c.relname = 'ingestion_event'
          and con.conname = 'ingestion_event_patient_tenant_fkey'
    ) then
        alter table tenant_analyticalrx_dev.ingestion_event
            add constraint ingestion_event_patient_tenant_fkey
            foreign key (patient_id, tenant_id)
            references tenant_analyticalrx_dev.patient(id, tenant_id);
    end if;

    if not exists (
        select 1 from pg_constraint con
        join pg_class c on c.oid = con.conrelid
        join pg_namespace n on n.oid = c.relnamespace
        where n.nspname = 'tenant_analyticalrx_dev'
          and c.relname = 'stg_primerx_refills_due'
          and con.conname = 'stg_primerx_refills_due_patient_tenant_fkey'
    ) then
        alter table tenant_analyticalrx_dev.stg_primerx_refills_due
            add constraint stg_primerx_refills_due_patient_tenant_fkey
            foreign key (patient_id, tenant_id)
            references tenant_analyticalrx_dev.patient(id, tenant_id);
    end if;

    if not exists (
        select 1 from pg_constraint con
        join pg_class c on c.oid = con.conrelid
        join pg_namespace n on n.oid = c.relnamespace
        where n.nspname = 'tenant_analyticalrx_dev'
          and c.relname = 'stg_primerx_refills_due'
          and con.conname = 'stg_primerx_refills_due_verified_fill_token_fkey'
    ) then
        alter table tenant_analyticalrx_dev.stg_primerx_refills_due
            add constraint stg_primerx_refills_due_verified_fill_token_fkey
            foreign key (tenant_id, verified_fill_reference_token)
            references tenant_analyticalrx_dev.source_rx_reference(tenant_id, fill_reference_token);
    end if;

    if not exists (
        select 1 from pg_constraint con
        join pg_class c on c.oid = con.conrelid
        join pg_namespace n on n.oid = c.relnamespace
        where n.nspname = 'tenant_analyticalrx_dev'
          and c.relname = 'stg_primerx_refills_due'
          and con.conname = 'stg_primerx_refills_due_patient_resolution_status_check'
    ) then
        alter table tenant_analyticalrx_dev.stg_primerx_refills_due
            add constraint stg_primerx_refills_due_patient_resolution_status_check
            check (patient_resolution_status in ('NOT_PROVIDED', 'RESOLVED', 'NEEDS_REVIEW'));
    end if;

    if not exists (
        select 1 from pg_constraint con
        join pg_class c on c.oid = con.conrelid
        join pg_namespace n on n.oid = c.relnamespace
        where n.nspname = 'tenant_analyticalrx_dev'
          and c.relname = 'stg_primerx_refills_due'
          and con.conname = 'stg_primerx_refills_due_fill_reconciliation_status_check'
    ) then
        alter table tenant_analyticalrx_dev.stg_primerx_refills_due
            add constraint stg_primerx_refills_due_fill_reconciliation_status_check
            check (fill_reconciliation_status in (
                'NOT_PROVIDED',
                'LINKED',
                'UNCONFIRMED_CYCLE_MAPPING',
                'NEEDS_REVIEW'
            ));
    end if;
end
$$;

create index if not exists idx_source_rx_ref_patient
    on tenant_analyticalrx_dev.source_rx_reference (tenant_id, patient_id)
    where patient_id is not null;

create index if not exists idx_stg_primerx_refills_due_patient
    on tenant_analyticalrx_dev.stg_primerx_refills_due (tenant_id, pharmacy_key, patient_id)
    where patient_id is not null;

create index if not exists idx_stg_primerx_refills_due_fill_token
    on tenant_analyticalrx_dev.stg_primerx_refills_due (tenant_id, pharmacy_key, verified_fill_reference_token)
    where verified_fill_reference_token is not null;

do $$
declare
    app_role text;
begin
    foreach app_role in array array['analyticalrx_app_rw', 'analyticalrx_data_platform_password_rw'] loop
        if exists (select 1 from pg_roles where rolname = app_role) then
            execute format('grant select on control_plane.source_integration_config to %I', app_role);
            execute format(
                'grant select, insert, update on tenant_analyticalrx_dev.patient, '
                || 'tenant_analyticalrx_dev.patient_source_reference, '
                || 'tenant_analyticalrx_dev.patient_identity_review to %I',
                app_role
            );
            execute format(
                'grant select, insert on tenant_analyticalrx_dev.patient_source_provenance to %I',
                app_role
            );
            execute format(
                'grant usage, select on sequence tenant_analyticalrx_dev.patient_id_seq, '
                || 'tenant_analyticalrx_dev.patient_source_reference_id_seq, '
                || 'tenant_analyticalrx_dev.patient_source_provenance_id_seq, '
                || 'tenant_analyticalrx_dev.patient_identity_review_id_seq to %I',
                app_role
            );
        end if;
    end loop;
end
$$;

commit;
