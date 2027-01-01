-- V2: Shared tenant-isolated "app" schema (safe canonical & operational tables) and
-- "restricted" schema (raw archive, patient source references, source Rx references).
-- Report staging tables are intentionally kept out of this core ingestion migration.

begin;

create schema if not exists app;
create schema if not exists restricted;

-- =============================================================================
-- 1. Core reference & identity tables in schema "app"
-- =============================================================================

create table app.pharmacy (
    id bigint generated always as identity primary key,
    tenant_id bigint not null references control_plane.tenant_registry(id),
    pharmacy_key text not null check (pharmacy_key ~ '^[a-zA-Z0-9][a-zA-Z0-9_-]{0,63}$'),
    source_system text not null check (source_system = lower(trim(source_system)) and length(source_system) > 0),
    source_pharmacy_id text check (source_pharmacy_id is null or length(trim(source_pharmacy_id)) > 0),
    display_name text not null check (length(trim(display_name)) > 0),
    npi text check (npi is null or npi ~ '^[0-9]{10}$'),
    ncpdp text check (ncpdp is null or ncpdp ~ '^[0-9]{7}$'),
    state_code text check (state_code is null or state_code ~ '^[A-Z]{2}$'),
    time_zone text check (time_zone is null or length(trim(time_zone)) > 0),
    status text not null default 'active' check (status in ('active', 'inactive')),
    created_at timestamptz not null default now(),
    updated_at timestamptz not null default now(),
    unique (id, tenant_id),
    unique (tenant_id, pharmacy_key)
);

-- Partial unique indexes allow multiple pharmacies to onboard before external IDs are filled in.
create unique index uq_pharmacy_source_id
    on app.pharmacy (tenant_id, source_system, source_pharmacy_id)
    where source_pharmacy_id is not null;
create unique index uq_pharmacy_tenant_npi
    on app.pharmacy (tenant_id, npi)
    where npi is not null;
create unique index uq_pharmacy_tenant_ncpdp
    on app.pharmacy (tenant_id, ncpdp)
    where ncpdp is not null;
create index idx_pharmacy_tenant_status
    on app.pharmacy (tenant_id, status);

-- Now that app.pharmacy lives in a single shared schema, control_plane pharmacy access
-- and trusted integration routing enforce real foreign keys to (tenant_id, pharmacy_key).
create table control_plane.user_pharmacy_access (
    id bigint generated always as identity primary key,
    user_id bigint not null,
    tenant_id bigint not null,
    pharmacy_key text not null,
    status text not null default 'active' check (status in ('active', 'inactive')),
    created_at timestamptz not null default now(),
    updated_at timestamptz not null default now(),
    unique (user_id, tenant_id, pharmacy_key),
    foreign key (user_id, tenant_id)
        references control_plane.app_user(id, tenant_id) on delete cascade,
    foreign key (tenant_id, pharmacy_key)
        references app.pharmacy(tenant_id, pharmacy_key)
);

create index idx_user_pharmacy_access_user_status
    on control_plane.user_pharmacy_access (user_id, status);

create table control_plane.source_integration_config (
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
    updated_at timestamptz not null default now(),
    foreign key (tenant_id, pharmacy_key)
        references app.pharmacy(tenant_id, pharmacy_key)
);

create unique index uq_source_integration_active_pharmacy
    on control_plane.source_integration_config (tenant_id, source_system, pharmacy_key)
    where status = 'active' and pharmacy_key is not null;
create index idx_source_integration_tenant_system
    on control_plane.source_integration_config (tenant_id, source_system, status);

create table app.patient (
    id bigint generated always as identity primary key,
    tenant_id bigint not null references control_plane.tenant_registry(id),
    status text not null default 'active' check (status in ('active', 'merged', 'inactive')),
    merged_into_patient_id bigint,
    created_at timestamptz not null default now(),
    updated_at timestamptz not null default now(),
    unique (id, tenant_id),
    check (merged_into_patient_id is null or merged_into_patient_id <> id),
    foreign key (merged_into_patient_id, tenant_id)
        references app.patient(id, tenant_id)
);

create index idx_patient_tenant_status
    on app.patient (tenant_id, status);

create table app.drug (
    id bigint generated always as identity primary key,
    tenant_id bigint not null references control_plane.tenant_registry(id),
    source_system text not null check (source_system = lower(trim(source_system)) and length(source_system) > 0),
    source_drug_id text,
    ndc text check (ndc is null or ndc ~ '^[0-9]{11}$'),
    drug_name text,
    generic_name text,
    brand_name text,
    is_brand boolean,
    strength text,
    strength_unit text,
    form text,
    manufacturer_name text,
    drug_class text,
    unit_of_measure text,
    quantity_per_pack numeric(12,3),
    first_seen_at timestamptz not null default now(),
    last_seen_at timestamptz not null default now(),
    created_at timestamptz not null default now(),
    updated_at timestamptz not null default now(),
    unique (id, tenant_id)
);

create unique index uq_drug_source_ndc
    on app.drug (tenant_id, source_system, ndc)
    where ndc is not null;
create unique index uq_drug_source_drug_id
    on app.drug (tenant_id, source_system, source_drug_id)
    where source_drug_id is not null;
create index idx_drug_tenant_name
    on app.drug (tenant_id, drug_name);

create table app.payer (
    id bigint generated always as identity primary key,
    tenant_id bigint not null references control_plane.tenant_registry(id),
    source_system text not null check (source_system = lower(trim(source_system)) and length(source_system) > 0),
    source_payer_id text,
    payer_type text not null default 'insurance' check (
        payer_type in ('insurance', 'discount_card', 'government', 'other', 'unknown')
    ),
    payer_name text,
    payer_bin text,
    payer_pcn text,
    first_seen_at timestamptz not null default now(),
    last_seen_at timestamptz not null default now(),
    created_at timestamptz not null default now(),
    updated_at timestamptz not null default now(),
    unique (id, tenant_id)
);

create unique index uq_payer_source_id
    on app.payer (tenant_id, source_system, source_payer_id)
    where source_payer_id is not null;
create unique index uq_payer_bin_pcn_name
    on app.payer (
        tenant_id,
        source_system,
        coalesce(payer_bin, ''),
        coalesce(payer_pcn, ''),
        coalesce(payer_name, '')
    )
    where payer_bin is not null or payer_pcn is not null or payer_name is not null;
create index idx_payer_tenant_name
    on app.payer (tenant_id, payer_name);

-- =============================================================================
-- 2. Restricted ingestion & identity mapping tables in schema "restricted"
--    Dashboard API DB roles have ZERO USAGE on this schema.
-- =============================================================================

-- Raw payload archive: tenant_id is NOT NULL (resolved from trusted integration config).
-- Supports either short-term JSONB retention or S3-object archival (raw_payload_s3_key).
-- Child FKs use ON DELETE SET NULL so 30-day retention purges never fail.
create table restricted.raw_payload_archive (
    id bigint generated always as identity primary key,
    tenant_id bigint not null references control_plane.tenant_registry(id),
    pharmacy_id bigint,
    message_id text not null,
    source_pharmacy_id text,
    source_system text not null check (source_system = lower(trim(source_system)) and length(source_system) > 0),
    source_event_type text not null,
    raw_payload jsonb,
    raw_payload_s3_key text,
    raw_payload_sha256 text not null check (raw_payload_sha256 ~ '^[0-9a-f]{64}$'),
    payload_size_bytes integer check (payload_size_bytes is null or payload_size_bytes >= 0),
    received_at timestamptz not null default now(),
    retention_until date not null default (current_date + 30),
    created_at timestamptz not null default now(),
    unique (id, tenant_id),
    unique (tenant_id, message_id),
    unique (tenant_id, source_system, raw_payload_sha256),
    check (raw_payload is not null or raw_payload_s3_key is not null),
    foreign key (pharmacy_id, tenant_id)
        references app.pharmacy(id, tenant_id)
);

create index idx_raw_payload_retention
    on restricted.raw_payload_archive (retention_until);
create index idx_raw_payload_tenant_received
    on restricted.raw_payload_archive (tenant_id, received_at desc);

create table restricted.patient_source_reference (
    id bigint generated always as identity primary key,
    tenant_id bigint not null references control_plane.tenant_registry(id),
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
    first_seen_at timestamptz not null default now(),
    last_seen_at timestamptz not null default now(),
    created_at timestamptz not null default now(),
    updated_at timestamptz not null default now(),
    unique (id, tenant_id),
    unique (tenant_id, source_system, issuing_scope, identifier_type, exact_lookup_token),
    foreign key (patient_id, tenant_id)
        references app.patient(id, tenant_id),
    foreign key (established_by_raw_archive_id, tenant_id)
        references restricted.raw_payload_archive(id, tenant_id)
        on delete set null (established_by_raw_archive_id),
    check (
        (encrypted_source_identifier is null and encryption_key_id is null)
        or (encrypted_source_identifier is not null and length(trim(encryption_key_id)) > 0)
    )
);

create index idx_patient_source_ref_patient
    on restricted.patient_source_reference (tenant_id, patient_id);
create index idx_patient_source_ref_numeric_equiv
    on restricted.patient_source_reference (
        tenant_id, source_system, issuing_scope, identifier_type, numeric_equivalence_token
    )
    where numeric_equivalence_token is not null;

create table restricted.patient_source_provenance (
    id bigint generated always as identity primary key,
    tenant_id bigint not null references control_plane.tenant_registry(id),
    patient_id bigint not null,
    patient_source_reference_id bigint not null,
    pharmacy_id bigint,
    source_kind text not null check (source_kind in ('WEBHOOK', 'REPORT_UPLOAD')),
    source_reference_key text not null check (length(trim(source_reference_key)) > 0),
    resolution_outcome text not null check (resolution_outcome in ('CREATED', 'MATCHED', 'KEY_ROTATED_MATCH')),
    raw_payload_archive_id bigint,
    observed_at timestamptz not null default now(),
    unique (tenant_id, source_kind, source_reference_key),
    foreign key (patient_id, tenant_id)
        references app.patient(id, tenant_id),
    foreign key (patient_source_reference_id, tenant_id)
        references restricted.patient_source_reference(id, tenant_id),
    foreign key (pharmacy_id, tenant_id)
        references app.pharmacy(id, tenant_id),
    foreign key (raw_payload_archive_id, tenant_id)
        references restricted.raw_payload_archive(id, tenant_id)
        on delete set null (raw_payload_archive_id)
);

create index idx_patient_source_provenance_patient
    on restricted.patient_source_provenance (tenant_id, patient_id, observed_at desc);

create table restricted.source_rx_reference (
    id bigint generated always as identity primary key,
    tenant_id bigint not null references control_plane.tenant_registry(id),
    pharmacy_id bigint not null,
    patient_id bigint,
    source_system text not null check (source_system = lower(trim(source_system)) and length(source_system) > 0),
    source_pharmacy_id text,
    rx_no text not null check (length(trim(rx_no)) > 0),
    refill_no text,
    prescription_reference_token text not null check (length(trim(prescription_reference_token)) > 0),
    fill_reference_token text not null check (length(trim(fill_reference_token)) > 0),
    first_seen_at timestamptz not null default now(),
    last_seen_at timestamptz not null default now(),
    created_at timestamptz not null default now(),
    updated_at timestamptz not null default now(),
    unique (id, tenant_id),
    unique (tenant_id, fill_reference_token),
    foreign key (pharmacy_id, tenant_id)
        references app.pharmacy(id, tenant_id),
    foreign key (patient_id, tenant_id)
        references app.patient(id, tenant_id)
);

create unique index uq_source_rx_ref_rx_fill
    on restricted.source_rx_reference (tenant_id, pharmacy_id, source_system, rx_no, coalesce(refill_no, ''));
create index idx_source_rx_ref_prescription_token
    on restricted.source_rx_reference (tenant_id, prescription_reference_token);
create index idx_source_rx_ref_patient
    on restricted.source_rx_reference (tenant_id, patient_id)
    where patient_id is not null;

-- =============================================================================
-- 3. Core ingestion, canonical event stream, and fill-level state in schema "app"
-- =============================================================================

create table app.patient_identity_review (
    id bigint generated always as identity primary key,
    tenant_id bigint not null references control_plane.tenant_registry(id),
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
    created_at timestamptz not null default now(),
    updated_at timestamptz not null default now(),
    unique (tenant_id, source_kind, source_reference_key, reason_code),
    foreign key (pharmacy_id, tenant_id)
        references app.pharmacy(id, tenant_id),
    foreign key (candidate_patient_id, tenant_id)
        references app.patient(id, tenant_id),
    foreign key (conflicting_patient_id, tenant_id)
        references app.patient(id, tenant_id),
    foreign key (raw_payload_archive_id, tenant_id)
        references restricted.raw_payload_archive(id, tenant_id)
        on delete set null (raw_payload_archive_id)
);

create index idx_patient_identity_review_open
    on app.patient_identity_review (tenant_id, status, created_at desc);

create table app.ingestion_event (
    id bigint generated always as identity primary key,
    tenant_id bigint not null references control_plane.tenant_registry(id),
    pharmacy_id bigint,
    patient_id bigint,
    source_system text not null check (source_system = lower(trim(source_system)) and length(source_system) > 0),
    source_event_id text,
    source_event_type text not null,
    receiver_request_id text,
    idempotency_key text not null check (length(trim(idempotency_key)) > 0),
    source_rx_reference_id bigint,
    raw_payload_archive_id bigint,
    received_at timestamptz not null default now(),
    queued_at timestamptz,
    processing_started_at timestamptz,
    processed_at timestamptz,
    status text not null check (
        status in (
            'received', 'queued', 'processing', 'processed',
            'failed', 'duplicate', 'unsupported_event_type', 'needs_enrichment'
        )
    ),
    phi_suppression_status text not null default 'not_started' check (
        phi_suppression_status in ('not_started', 'suppressed', 'not_required', 'failed')
    ),
    duplicate_of bigint,
    failure_code text,
    failure_reason text,
    schema_version text,
    created_at timestamptz not null default now(),
    updated_at timestamptz not null default now(),
    unique (id, tenant_id),
    unique (tenant_id, source_system, idempotency_key),
    foreign key (pharmacy_id, tenant_id)
        references app.pharmacy(id, tenant_id),
    foreign key (patient_id, tenant_id)
        references app.patient(id, tenant_id),
    foreign key (source_rx_reference_id, tenant_id)
        references restricted.source_rx_reference(id, tenant_id),
    foreign key (raw_payload_archive_id, tenant_id)
        references restricted.raw_payload_archive(id, tenant_id)
        on delete set null (raw_payload_archive_id),
    foreign key (duplicate_of, tenant_id)
        references app.ingestion_event(id, tenant_id)
);

create index idx_ingestion_event_status_received
    on app.ingestion_event (tenant_id, status, received_at desc);
create index idx_ingestion_event_source_type
    on app.ingestion_event (tenant_id, source_system, source_event_type, received_at desc);

-- Immutable canonical event stream (one row per processed webhook event).
create table app.pharmacy_event (
    id bigint generated always as identity primary key,
    tenant_id bigint not null references control_plane.tenant_registry(id),
    pharmacy_id bigint not null,
    ingestion_event_id bigint not null,
    drug_id bigint,
    source_system text not null check (source_system = lower(trim(source_system)) and length(source_system) > 0),
    source_event_type text not null,
    canonical_event_type text not null check (
        canonical_event_type in (
            'patient_created', 'patient_updated', 'prescription_saved', 'prescription_filed',
            'claim_billed', 'claim_reversed', 'claim_rejected',
            'fulfillment_picked_up', 'fulfillment_delivery', 'fulfillment_shipped',
            'label_printed', 'drug_pick_verification_done', 'rph_verification_done',
            'erx_received', 'workflow_transition', 'prescription_deleted', 'unknown'
        )
    ),
    event_timestamp timestamptz,
    business_date date,
    prescription_reference_token text,
    fill_reference_token text,
    date_ordered timestamptz,
    date_filled timestamptz,
    date_dispensed timestamptz,
    date_picked_up timestamptz,
    picked_up_flag boolean,
    days_supply integer check (days_supply is null or days_supply >= 0),
    auth_refills integer check (auth_refills is null or auth_refills >= 0),
    total_refills integer check (total_refills is null or total_refills >= 0),
    quantity_ordered numeric(12,3),
    quantity_dispensed numeric(12,3),
    quantity_remaining numeric(12,3),
    rx_status text,
    claim_status text,
    fulfillment_status text,
    queue_status text,
    order_status text,
    refill_queue_status text,
    verification_status text,
    label_printed_flag boolean,
    copay_collected_flag boolean,
    delivery_method text,
    bill_type text,
    rx_origin_code text,
    rx_origin_description text,
    prescriber_npi text,
    total_amount numeric(12,2),
    ingredient_cost_amount numeric(12,2),
    dispensing_fee_amount numeric(12,2),
    other_fee_amount numeric(12,2),
    other_amount numeric(12,2),
    tax_amount numeric(12,2),
    discount_amount numeric(12,2),
    amount_due numeric(12,2),
    reversal_flag boolean not null default false,
    rejection_code text,
    rejection_reason_category text,
    enrichment_status text not null default 'not_required' check (
        enrichment_status in ('not_required', 'pending', 'complete', 'failed')
    ),
    data_quality_status text not null default 'valid' check (
        data_quality_status in ('valid', 'partial', 'invalid', 'needs_review')
    ),
    enriched_at timestamptz,
    created_at timestamptz not null default now(),
    updated_at timestamptz not null default now(),
    unique (id, tenant_id),
    unique (tenant_id, ingestion_event_id),
    foreign key (pharmacy_id, tenant_id)
        references app.pharmacy(id, tenant_id),
    foreign key (ingestion_event_id, tenant_id)
        references app.ingestion_event(id, tenant_id),
    foreign key (drug_id, tenant_id)
        references app.drug(id, tenant_id)
);

create index idx_pharmacy_event_business_date
    on app.pharmacy_event (tenant_id, pharmacy_id, business_date desc);
create index idx_pharmacy_event_type
    on app.pharmacy_event (tenant_id, canonical_event_type, business_date desc);
create index idx_pharmacy_event_fill_token
    on app.pharmacy_event (tenant_id, pharmacy_id, fill_reference_token)
    where fill_reference_token is not null;
create index idx_pharmacy_event_pickup_fill
    on app.pharmacy_event (tenant_id, pharmacy_id, fill_reference_token, date_picked_up)
    where canonical_event_type = 'fulfillment_picked_up' and fill_reference_token is not null;
create index idx_pharmacy_event_drug
    on app.pharmacy_event (tenant_id, drug_id, business_date desc)
    where drug_id is not null;

create table app.event_payment (
    id bigint generated always as identity primary key,
    tenant_id bigint not null references control_plane.tenant_registry(id),
    pharmacy_id bigint not null,
    pharmacy_event_id bigint not null,
    payer_id bigint,
    payment_type text not null check (
        payment_type in ('insurance', 'cash', 'patient_pay', 'other', 'unknown')
    ),
    payer_sequence text check (
        payer_sequence in ('primary', 'secondary', 'tertiary', 'patient', 'cash', 'other')
    ),
    billed_amount numeric(12,2),
    paid_amount numeric(12,2),
    patient_responsibility_amount numeric(12,2),
    copay_paid_amount numeric(12,2),
    payment_status text,
    created_at timestamptz not null default now(),
    updated_at timestamptz not null default now(),
    check (payment_type <> 'cash' or payer_id is null),
    foreign key (pharmacy_id, tenant_id)
        references app.pharmacy(id, tenant_id),
    foreign key (pharmacy_event_id, tenant_id)
        references app.pharmacy_event(id, tenant_id) on delete cascade,
    foreign key (payer_id, tenant_id)
        references app.payer(id, tenant_id)
);

create index idx_event_payment_event
    on app.event_payment (tenant_id, pharmacy_event_id);
create index idx_event_payment_payer
    on app.event_payment (tenant_id, payer_id)
    where payer_id is not null;
create unique index uq_event_payment_sequence
    on app.event_payment (tenant_id, pharmacy_event_id, payment_type, coalesce(payer_sequence, ''));

-- Current-state fill projection (one row per verified prescription fill cycle).
-- Prevents double-counting revenue/dispense volume across multiple webhook events for one fill.
create table app.prescription_fill (
    id bigint generated always as identity primary key,
    tenant_id bigint not null references control_plane.tenant_registry(id),
    pharmacy_id bigint not null,
    patient_id bigint,
    drug_id bigint,
    source_system text not null check (source_system = lower(trim(source_system)) and length(source_system) > 0),
    prescription_reference_token text not null,
    fill_reference_token text not null,
    latest_pharmacy_event_id bigint,
    latest_canonical_event_type text,
    claim_status text,
    fulfillment_status text,
    date_ordered timestamptz,
    date_filled timestamptz,
    date_picked_up timestamptz,
    picked_up_flag boolean not null default false,
    reversed_flag boolean not null default false,
    days_supply integer check (days_supply is null or days_supply >= 0),
    quantity_dispensed numeric(12,3),
    net_total_amount numeric(12,2),
    net_insurance_paid_amount numeric(12,2),
    net_patient_copay_amount numeric(12,2),
    last_event_at timestamptz,
    created_at timestamptz not null default now(),
    updated_at timestamptz not null default now(),
    unique (id, tenant_id),
    unique (tenant_id, pharmacy_id, fill_reference_token),
    foreign key (pharmacy_id, tenant_id)
        references app.pharmacy(id, tenant_id),
    foreign key (patient_id, tenant_id)
        references app.patient(id, tenant_id),
    foreign key (drug_id, tenant_id)
        references app.drug(id, tenant_id),
    foreign key (latest_pharmacy_event_id, tenant_id)
        references app.pharmacy_event(id, tenant_id)
);

create index idx_prescription_fill_pharmacy_filled
    on app.prescription_fill (tenant_id, pharmacy_id, date_filled desc);
create index idx_prescription_fill_patient
    on app.prescription_fill (tenant_id, patient_id)
    where patient_id is not null;

-- =============================================================================
-- 4. Automatic updated_at triggers
-- =============================================================================

create trigger trg_pharmacy_updated_at
    before update on app.pharmacy for each row execute function control_plane.set_updated_at();
create trigger trg_user_pharmacy_access_updated_at
    before update on control_plane.user_pharmacy_access for each row execute function control_plane.set_updated_at();
create trigger trg_source_integration_config_updated_at
    before update on control_plane.source_integration_config for each row execute function control_plane.set_updated_at();
create trigger trg_patient_updated_at
    before update on app.patient for each row execute function control_plane.set_updated_at();
create trigger trg_drug_updated_at
    before update on app.drug for each row execute function control_plane.set_updated_at();
create trigger trg_payer_updated_at
    before update on app.payer for each row execute function control_plane.set_updated_at();
create trigger trg_patient_source_reference_updated_at
    before update on restricted.patient_source_reference for each row execute function control_plane.set_updated_at();
create trigger trg_source_rx_reference_updated_at
    before update on restricted.source_rx_reference for each row execute function control_plane.set_updated_at();
create trigger trg_patient_identity_review_updated_at
    before update on app.patient_identity_review for each row execute function control_plane.set_updated_at();
create trigger trg_ingestion_event_updated_at
    before update on app.ingestion_event for each row execute function control_plane.set_updated_at();
create trigger trg_pharmacy_event_updated_at
    before update on app.pharmacy_event for each row execute function control_plane.set_updated_at();
create trigger trg_event_payment_updated_at
    before update on app.event_payment for each row execute function control_plane.set_updated_at();
create trigger trg_prescription_fill_updated_at
    before update on app.prescription_fill for each row execute function control_plane.set_updated_at();

commit;
