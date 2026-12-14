-- Apply after 2026-12-14-primerx-prescription-csv.sql.
begin;

alter table tenant_analyticalrx_dev.stg_primerx_rxs_not_picked_up
    add column source_cells jsonb
        check (jsonb_typeof(source_cells) = 'array' and jsonb_array_length(source_cells) = 40);

alter table tenant_analyticalrx_dev.stg_primerx_rxs_by_prescriber
    add column source_cells jsonb
        check (jsonb_typeof(source_cells) = 'array' and jsonb_array_length(source_cells) = 36);

commit;
