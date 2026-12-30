# Refills Due dashboard

`GET /api/v1/dashboards/refills-due` returns counts for the caller’s accessible
pharmacies. It uses the pharmacy’s IANA time zone and the time of the request.
Today and Tomorrow are individual days. This Week includes the remaining local
calendar days through Sunday, so the counts can overlap.

The read uses the most recently submitted successfully processed Refills Due
upload per pharmacy. A failed or queued replacement leaves that snapshot
available. The response includes the upload’s submission time. An empty
processed report returns zero counts. A missing report or time zone returns a
status with null counts. Report counts describe the rows the snapshot covers.

PrimeRx date-only values use `reported_due_date`. Existing timestamps and
offset-bearing imports are converted to dates in the pharmacy’s time zone.
The endpoint can collapse rows with the same verified canonical fill token and
due date. A linked fill with a recorded PrimeRx pickup at or before the request
is excluded. Conflicting due dates for a linked fill are excluded pending a
source correction. Unlinked rows remain report-row counts.

## Enablement and reconciliation

Apply the tenant migration in
[2026-12-30-refills-due-dashboard.sql](../database/manual-migrations/2026-12-30-refills-due-dashboard.sql)
before enabling the backend. Set each participating pharmacy’s `time_zone` to
its verified IANA time zone. Use the equivalent tenant schema for additional
tenants. A reload reads both committed report data and available canonical
pickup events.

Import currently leaves `verified_fill_reference_token` empty. Before filling
it automatically, confirm which cycle the export’s `NREFILL` identifies and
reconcile synthetic examples to the webhook’s `RxNo` and `RefillNo` in the same
tenant and pharmacy. The restricted source-reference table is the lookup
boundary. Carry only the verified opaque fill token into this read model.
The dashboard API returns counts and freshness without patient or prescription
identifiers.

Webhook-only due dates require a validated due-date field or an agreed
derivation with complete inputs. Keep that source and its freshness visible
when connecting it. The [refill worklist issue](https://github.com/analyticalrx/data-platform/issues/102)
tracks source validation and the operational queue.
