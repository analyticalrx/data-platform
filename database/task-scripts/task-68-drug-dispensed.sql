
-- ============================================================
-- TASK #68: SAVE DRUG DISPENSED REPORT ROWS
-- Table: tenant_analyticalrx_dev.stg_primerx_drug_dispensed
--
-- Purpose:
-- Store all 63 original PrimeRx Drug Dispensed report fields
-- along with 4 system fields.
--
-- This script documents the original three development stages.
-- The changes have already been applied in the dev database.
-- DO NOT rerun this full script against the existing table.
-- ============================================================


-- ============================================================
-- STEP 1: INITIAL TABLE CREATION
-- ============================================================
-- Initially created:
--   4 system columns
--   8 report columns
-- Total: 12 columns
-- ============================================================

CREATE TABLE tenant_analyticalrx_dev.stg_primerx_drug_dispensed (
    upload_id BIGINT NOT NULL,
    source_row_number BIGINT NOT NULL,
    tenant_id BIGINT NOT NULL,
    pharmacy_key TEXT NOT NULL,

    ndc TEXT,
    drug_name TEXT,
    manufacturer_name TEXT,
    brand_name TEXT,
    quantity_dispensed NUMERIC(12,3),
    days_supply INTEGER,
    quantity_ordered NUMERIC(12,3),
    fill_date DATE,

    PRIMARY KEY (upload_id, source_row_number)
);


-- ============================================================
-- STEP 2: ADD REMAINING REPORT FIELDS
-- ============================================================
-- Added 55 additional report columns using ALTER TABLE.
--
-- Before ALTER: 12 columns
-- Added:        55 columns
-- After ALTER:  67 columns
--
-- Initially the new columns used the src_ prefix.
-- ============================================================

ALTER TABLE tenant_analyticalrx_dev.stg_primerx_drug_dispensed
    ADD COLUMN IF NOT EXISTS src_billins TEXT,
    ADD COLUMN IF NOT EXISTS src_pattype TEXT,
    ADD COLUMN IF NOT EXISTS src_rxno TEXT,
    ADD COLUMN IF NOT EXISTS src_amount TEXT,
    ADD COLUMN IF NOT EXISTS src_pfee TEXT,
    ADD COLUMN IF NOT EXISTS src_othfee TEXT,
    ADD COLUMN IF NOT EXISTS src_othamt TEXT,
    ADD COLUMN IF NOT EXISTS src_discount TEXT,
    ADD COLUMN IF NOT EXISTS src_stax TEXT,
    ADD COLUMN IF NOT EXISTS src_copay TEXT,
    ADD COLUMN IF NOT EXISTS src_totamt TEXT,
    ADD COLUMN IF NOT EXISTS src_compound TEXT,
    ADD COLUMN IF NOT EXISTS src_pharmacist TEXT,
    ADD COLUMN IF NOT EXISTS src_technician TEXT,
    ADD COLUMN IF NOT EXISTS src_copaypaid TEXT,
    ADD COLUMN IF NOT EXISTS src_drgtype TEXT,
    ADD COLUMN IF NOT EXISTS src_strong TEXT,
    ADD COLUMN IF NOT EXISTS src_form TEXT,
    ADD COLUMN IF NOT EXISTS src_units TEXT,
    ADD COLUMN IF NOT EXISTS src_qntpack TEXT,
    ADD COLUMN IF NOT EXISTS src_uprice TEXT,
    ADD COLUMN IF NOT EXISTS src_trefills TEXT,
    ADD COLUMN IF NOT EXISTS src_nrefill TEXT,
    ADD COLUMN IF NOT EXISTS src_lname TEXT,
    ADD COLUMN IF NOT EXISTS src_fname TEXT,
    ADD COLUMN IF NOT EXISTS src_addrstr TEXT,
    ADD COLUMN IF NOT EXISTS src_addrct TEXT,
    ADD COLUMN IF NOT EXISTS src_addrst TEXT,
    ADD COLUMN IF NOT EXISTS src_addrzp TEXT,
    ADD COLUMN IF NOT EXISTS src_presaddr TEXT,
    ADD COLUMN IF NOT EXISTS src_phone TEXT,
    ADD COLUMN IF NOT EXISTS src_facilitycd TEXT,
    ADD COLUMN IF NOT EXISTS src_preslnm TEXT,
    ADD COLUMN IF NOT EXISTS src_presfnm TEXT,
    ADD COLUMN IF NOT EXISTS src_totalcost TEXT,
    ADD COLUMN IF NOT EXISTS src_gtotrxamt TEXT,
    ADD COLUMN IF NOT EXISTS src_rxpay_amt TEXT,
    ADD COLUMN IF NOT EXISTS src_totinsamt TEXT,
    ADD COLUMN IF NOT EXISTS src_patpaidamt TEXT,
    ADD COLUMN IF NOT EXISTS src_priins TEXT,
    ADD COLUMN IF NOT EXISTS src_secins TEXT,
    ADD COLUMN IF NOT EXISTS src_terins TEXT,
    ADD COLUMN IF NOT EXISTS src_priinspaid TEXT,
    ADD COLUMN IF NOT EXISTS src_secinspaid TEXT,
    ADD COLUMN IF NOT EXISTS src_terinspaid TEXT,
    ADD COLUMN IF NOT EXISTS src_bucketname TEXT,
    ADD COLUMN IF NOT EXISTS src_total TEXT,
    ADD COLUMN IF NOT EXISTS src_rxcount TEXT,
    ADD COLUMN IF NOT EXISTS src_presphone TEXT,
    ADD COLUMN IF NOT EXISTS src_totrxamount TEXT,
    ADD COLUMN IF NOT EXISTS src_druglotno TEXT,
    ADD COLUMN IF NOT EXISTS src_lotexpirydate TEXT,
    ADD COLUMN IF NOT EXISTS src_compounddrgname TEXT,
    ADD COLUMN IF NOT EXISTS src_ioureport TEXT,
    ADD COLUMN IF NOT EXISTS src_payer_type TEXT;


-- ============================================================
-- STEP 3: CORRECT COLUMN NAMING CONVENTION
-- ============================================================
-- The original 8 fields had descriptive database names.
-- The remaining 55 fields had src_ prefixes.
--
-- We standardized all 63 report columns to use the exact
-- original header names from the PrimeRx file.
--
-- Examples:
--   ndc            -> "NDC"
--   drug_name      -> "DRGNAME"
--   src_rxno       -> "RXNO"
--   src_billins    -> "BILLINS"
--   src_technician -> "Technician"
--
-- PostgreSQL double quotes preserve the exact header case.
-- These changes rename columns without deleting data.
-- ============================================================

DO $$
DECLARE
    col RECORD;
BEGIN
    FOR col IN
        SELECT * FROM (VALUES

            -- Original 8 report columns
            ('ndc', 'NDC'),
            ('drug_name', 'DRGNAME'),
            ('manufacturer_name', 'DRGMADE'),
            ('brand_name', 'DBrand'),
            ('quantity_dispensed', 'QUANT'),
            ('days_supply', 'DAYS'),
            ('quantity_ordered', 'QTY_ORD'),
            ('fill_date', 'DATEF'),

            -- Remaining 55 report columns
            ('src_billins', 'BILLINS'),
            ('src_pattype', 'pattype'),
            ('src_rxno', 'RXNO'),
            ('src_amount', 'AMOUNT'),
            ('src_pfee', 'PFEE'),
            ('src_othfee', 'OTHFEE'),
            ('src_othamt', 'OTHAMT'),
            ('src_discount', 'DISCOUNT'),
            ('src_stax', 'STAX'),
            ('src_copay', 'COPAY'),
            ('src_totamt', 'TOTAMT'),
            ('src_compound', 'COMPOUND'),
            ('src_pharmacist', 'PHARMACIST'),
            ('src_technician', 'Technician'),
            ('src_copaypaid', 'COPAYPAID'),
            ('src_drgtype', 'DRGTYPE'),
            ('src_strong', 'STRONG'),
            ('src_form', 'FORM'),
            ('src_units', 'UNITS'),
            ('src_qntpack', 'QNTPACK'),
            ('src_uprice', 'UPRICE'),
            ('src_trefills', 'TREFILLS'),
            ('src_nrefill', 'NREFILL'),
            ('src_lname', 'LNAME'),
            ('src_fname', 'FNAME'),
            ('src_addrstr', 'ADDRSTR'),
            ('src_addrct', 'ADDRCT'),
            ('src_addrst', 'ADDRST'),
            ('src_addrzp', 'ADDRZP'),
            ('src_presaddr', 'PresAddr'),
            ('src_phone', 'PHONE'),
            ('src_facilitycd', 'FACILITYCD'),
            ('src_preslnm', 'PRESLNM'),
            ('src_presfnm', 'PRESFNM'),
            ('src_totalcost', 'TotalCost'),
            ('src_gtotrxamt', 'GTotRxAmt'),
            ('src_rxpay_amt', 'RxPay_Amt'),
            ('src_totinsamt', 'TotInsAmt'),
            ('src_patpaidamt', 'PatPaidAmt'),
            ('src_priins', 'PriIns'),
            ('src_secins', 'SecIns'),
            ('src_terins', 'TerIns'),
            ('src_priinspaid', 'PriInsPaid'),
            ('src_secinspaid', 'SecInsPaid'),
            ('src_terinspaid', 'TerInsPaid'),
            ('src_bucketname', 'BucketName'),
            ('src_total', 'Total'),
            ('src_rxcount', 'RXCount'),
            ('src_presphone', 'PresPhone'),
            ('src_totrxamount', 'TotRxAmount'),
            ('src_druglotno', 'DrugLotNo'),
            ('src_lotexpirydate', 'LotExpiryDate'),
            ('src_compounddrgname', 'CompoundDrgName'),
            ('src_ioureport', 'IOUReport'),
            ('src_payer_type', 'PAYER_TYPE')

        ) AS mapping(old_name, new_name)
    LOOP
        EXECUTE format(
            'ALTER TABLE tenant_analyticalrx_dev.stg_primerx_drug_dispensed RENAME COLUMN %I TO %I',
            col.old_name,
            col.new_name
        );
    END LOOP;
END $$;


-- ============================================================
-- STEP 3 (CONTINUED): STORE RAW REPORT VALUES AS TEXT
-- ============================================================
-- The initial table had four typed report columns:
--   QUANT   - NUMERIC
--   DAYS    - INTEGER
--   QTY_ORD - NUMERIC
--   DATEF   - DATE
--
-- Converted them to TEXT so all 63 report fields
-- use the same raw-storage data type.
-- ============================================================

ALTER TABLE tenant_analyticalrx_dev.stg_primerx_drug_dispensed
    ALTER COLUMN "QUANT" TYPE TEXT USING "QUANT"::TEXT,
    ALTER COLUMN "DAYS" TYPE TEXT USING "DAYS"::TEXT,
    ALTER COLUMN "QTY_ORD" TYPE TEXT USING "QTY_ORD"::TEXT,
    ALTER COLUMN "DATEF" TYPE TEXT USING "DATEF"::TEXT;


-- ============================================================
-- FINAL VERIFICATION
-- ============================================================
-- Expected final result:
--   4 system columns
--   63 original report columns (TEXT)
--   67 total columns
-- ============================================================

SELECT
    column_name,
    data_type
FROM information_schema.columns
WHERE table_schema = 'tenant_analyticalrx_dev'
  AND table_name = 'stg_primerx_drug_dispensed'
ORDER BY ordinal_position;
