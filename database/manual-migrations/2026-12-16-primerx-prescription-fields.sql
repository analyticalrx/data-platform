-- Apply after 2026-12-14-primerx-prescription-csv.sql.
begin;

alter table tenant_analyticalrx_dev.stg_primerx_rxs_not_picked_up
    add column report_date text,
    add column pharmacy_name text,
    add column page_number text,
    add column report_title text,
    add column drug_filter text,
    add column patient_type_filter text,
    add column patient_name text,
    add column patient_phone text,
    add column rx_number text,
    add column refill_number text,
    add column fill_date text,
    add column drug_name text,
    add column quantity_text text,
    add column days_supply_text text,
    add column insurance text,
    add column prescriber_name text,
    add column insurance_paid text,
    add column patient_pay text,
    add column price text,
    add column ph_code text,
    add column report_total_scripts text,
    add column report_total_insurance_paid text,
    add column report_total_price text;

alter table tenant_analyticalrx_dev.stg_primerx_rxs_by_prescriber
    add column report_date text,
    add column pharmacy_name text,
    add column page_number text,
    add column report_title text,
    add column prescriber_name text,
    add column rx_number text,
    add column refill_number text,
    add column fill_date text,
    add column patient_name text,
    add column drug_name text,
    add column quantity_text text,
    add column days_supply_text text,
    add column insurance text,
    add column price text,
    add column prescriber_total_scripts text,
    add column prescriber_total_patients text,
    add column prescriber_total_price text,
    add column report_total_scripts text,
    add column report_total_patients text,
    add column report_total_price text;

-- Move any values saved by the earlier dev build into the named columns.

do $migration$
begin
    if exists (
        select 1 from information_schema.columns
        where table_schema = 'tenant_analyticalrx_dev'
          and table_name = 'stg_primerx_rxs_not_picked_up'
          and column_name = 'source_cells'
    ) then
        update tenant_analyticalrx_dev.stg_primerx_rxs_not_picked_up
        set report_date = source_cells ->> 1,
            pharmacy_name = source_cells ->> 2,
            page_number = source_cells ->> 4,
            report_title = source_cells ->> 5,
            drug_filter = source_cells ->> 6,
            patient_type_filter = source_cells ->> 7,
            patient_name = source_cells ->> 22,
            patient_phone = source_cells ->> 23,
            rx_number = source_cells ->> 24,
            refill_number = source_cells ->> 25,
            fill_date = source_cells ->> 26,
            drug_name = source_cells ->> 27,
            quantity_text = source_cells ->> 28,
            days_supply_text = source_cells ->> 29,
            insurance = source_cells ->> 30,
            prescriber_name = source_cells ->> 31,
            insurance_paid = source_cells ->> 32,
            patient_pay = source_cells ->> 33,
            price = source_cells ->> 34,
            ph_code = source_cells ->> 35,
            report_total_scripts = source_cells ->> 37,
            report_total_insurance_paid = source_cells ->> 38,
            report_total_price = source_cells ->> 39
        where source_cells is not null;

        alter table tenant_analyticalrx_dev.stg_primerx_rxs_not_picked_up drop column source_cells;
    end if;

    if exists (
        select 1 from information_schema.columns
        where table_schema = 'tenant_analyticalrx_dev'
          and table_name = 'stg_primerx_rxs_by_prescriber'
          and column_name = 'source_cells'
    ) then
        update tenant_analyticalrx_dev.stg_primerx_rxs_by_prescriber
        set report_date = source_cells ->> 1,
            pharmacy_name = source_cells ->> 2,
            page_number = source_cells ->> 4,
            report_title = source_cells ->> 5,
            prescriber_name = source_cells ->> 16,
            rx_number = source_cells ->> 17,
            refill_number = source_cells ->> 18,
            fill_date = source_cells ->> 19,
            patient_name = source_cells ->> 20,
            drug_name = source_cells ->> 21,
            quantity_text = source_cells ->> 22,
            days_supply_text = source_cells ->> 23,
            insurance = source_cells ->> 24,
            price = source_cells ->> 25,
            prescriber_total_scripts = source_cells ->> 27,
            prescriber_total_patients = source_cells ->> 29,
            prescriber_total_price = source_cells ->> 30,
            report_total_scripts = source_cells ->> 32,
            report_total_patients = source_cells ->> 34,
            report_total_price = source_cells ->> 35
        where source_cells is not null;

        alter table tenant_analyticalrx_dev.stg_primerx_rxs_by_prescriber drop column source_cells;
    end if;

end
$migration$;

commit;
