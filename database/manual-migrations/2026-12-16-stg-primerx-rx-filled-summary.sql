-- Review the Rx Filled Summary mapping in #63
-- before applying this dev tenant migration.

begin;

create table tenant_analyticalrx_dev.stg_primerx_rx_filled_summary (

    upload_id bigint not null,
    source_row_number bigint not null,
    tenant_id bigint not null,
    pharmacy_key text not null,

    "Ins" text,
    "Rx Count" text,
    "Amount" text,
    "Copay" text,
    "Tot. Pats" text,
    "Profit" text,
    "SDRA(MFP):$" text,

    primary key (upload_id, source_row_number)
);

grant select, insert
    on tenant_analyticalrx_dev.stg_primerx_rx_filled_summary
    to analyticalrx_data_platform_password_rw;

commit;
