# PrimeRx CSV imports for #74 and #76

Review the mappings in #63 before applying the manual migration dated 2026-12-14. Set `app.report-uploads.prescription-csv-enabled=true` after migration. The upload API discovers both workflows automatically.

| Report | Input and synthetic row count | Tenant staging table | Proposed mapping |
| --- | --- | --- | --- |
| #74 RXS_NOT_PICKED_UP | october_rxs_not_pickedupcsv.csv (169) | stg_primerx_rxs_not_picked_up | Qty → quantity, Dys → days_supply |
| #76 RXS_BY_PRESCRIBER | october_rxs_by_perscriber.csv (447) | stg_primerx_rxs_by_prescriber | Qty → quantity, Days → days_supply |

Dev has pharmacy_event.quantity_dispensed (numeric 12,3) and pharmacy_event.days_supply (integer). Use those types for the nonnegative staging values. Confirm the meaning of Qty and Dys/Days before any canonical writes. A prescription awaiting pickup does not establish a completed dispensing event.

Each CSV record contains its own labels, detail and totals. Count records starting at 1, including the first record. Quoted line breaks do not start new records. Compare the pharmacy label on every record with the active pharmacy display name (trimmed, case insensitive). The synthetic files use Example Pharmacy. Use the receipt for upload, tenant and pharmacy ownership. Discard all other source values including patient, prescriber, prescription, financial, free-text and total fields. The two tables were missing from dev at review time.
