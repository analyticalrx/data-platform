-- Apply after the Refills Due staging table exists.
begin;

alter table tenant_analyticalrx_dev.pharmacy
    add column if not exists time_zone text;

alter table tenant_analyticalrx_dev.stg_primerx_refills_due
    add column if not exists reported_due_date date,
    add column if not exists verified_fill_reference_token text;

comment on column tenant_analyticalrx_dev.pharmacy.time_zone is
    'IANA time zone confirmed for the pharmacy, used for pharmacy-local date buckets';
comment on column tenant_analyticalrx_dev.stg_primerx_refills_due.reported_due_date is
    'Calendar date from a date-only export field, independent of the legacy timestamp';
comment on column tenant_analyticalrx_dev.stg_primerx_refills_due.verified_fill_reference_token is
    'Opaque canonical fill token for the due refill cycle, populated only by a verified source mapping';

commit;
