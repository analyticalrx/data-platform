# PrimeRx CSV imports for #74 and #76

Review the mappings in #63. Before deploying the workers, apply `2026-12-14-primerx-prescription-csv.sql` and then `2026-12-16-primerx-prescription-fields.sql` as the schema owner. The upload API discovers both workflows automatically.

| Report | Input and synthetic row count | Tenant staging table | Proposed mapping |
| --- | --- | --- | --- |
| #74 RXS_NOT_PICKED_UP | october_rxs_not_pickedupcsv.csv (169) | stg_primerx_rxs_not_picked_up | Qty → quantity, Dys → days_supply |
| #76 RXS_BY_PRESCRIBER | october_rxs_by_perscriber.csv (447) | stg_primerx_rxs_by_prescriber | Qty → quantity, Days → days_supply |

Dev has pharmacy_event.quantity_dispensed (numeric 12,3) and pharmacy_event.days_supply (integer). Use those types for the nonnegative staging values. Confirm the meaning of Qty and Dys/Days before any canonical writes. A prescription awaiting pickup does not establish a completed dispensing event.

Each CSV record contains its own labels, detail and totals. Count records starting at 1, including the first record. Quoted line breaks do not start new records. Compare the pharmacy label on every record with the active pharmacy display name (trimmed, case insensitive). The synthetic files use Example Pharmacy. Use the receipt for upload, tenant and pharmacy ownership. Save the detail fields, date, pharmacy name, page number, report title and reported totals in named staging columns. The Not Picked-up export also stores the two report filters. The Prescriber export stores both prescriber and overall totals. The repeated CSV labels and footer markers are validated by the parser.

Source values remain text to preserve the exact format of identifiers, dates, amounts and blanks. `quantity_text` and `days_supply_text` retain the original formatting alongside the typed `quantity` and `days_supply` fields. The migration backfills the named columns for uploads processed with the earlier JSON staging format. Uploads processed before full source values were stored still require a reimport to recover the missing fields.
