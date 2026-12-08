-- Review the Refills Due mapping in #63 before applying this dev tenant migration.
-- Requires control_plane.upload_receipt with a BIGINT upload_id primary key.
begin;

create table tenant_analyticalrx_dev.stg_primerx_refills_due (
    upload_id bigint not null references control_plane.upload_receipt(upload_id),
    source_row_number bigint not null check (source_row_number > 0),
    tenant_id bigint not null,
    pharmacy_key text not null,
    ndc text not null check (ndc ~ '^[0-9]{11}$'),
    refill_due_at timestamptz not null,
    quantity numeric(12,3) not null check (quantity > 0),
    days_supply integer not null check (days_supply >= 0),
    primary key (upload_id, source_row_number),
    foreign key (tenant_id, pharmacy_key)
        references tenant_analyticalrx_dev.pharmacy(tenant_id, pharmacy_key)
);

grant select, insert on tenant_analyticalrx_dev.stg_primerx_refills_due
    to analyticalrx_data_platform_password_rw;

commit;
