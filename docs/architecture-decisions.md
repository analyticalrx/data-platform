# Data Platform architecture decisions

Last updated December 30, 2026.

Use this log to pick up decisions that span the backend, UI, and PrimeRx
integration. The deployed schema, merged code, and linked GitHub issues establish
what is live. Record later decisions with the date, the reason, the implementation
status, and the remaining validation. Keep superseded decisions in Git history.

## Patient identity and source identifiers

**Implemented and verified locally on December 30, 2026 on branch `feature/patient-identity-refill-reconciliation`. Migration and live rollout are pending.**

AnalyticalRx needs its own patient identity for future refill and billing workflows.
Keep one stable, generated patient ID per tenant. Preserve a restricted link to
the upstream patient ID so that the app can reconcile imports and retrieve an
approved identifier when an operational workflow requires it.

| Implemented record | Purpose |
| --- | --- |
| `control_plane.source_integration_config` | Trusted non-PHI routing configuration binding an `integration_key` and `(tenant_id, source_system, pharmacy_key)` to an `installation_key`, `patient_numbering_scope` (`PHARMACY` default or `INSTALLATION`), `refill_cycle_mapping` (`UNCONFIRMED` default), and `store_encrypted_patient_id` flag. |
| `patient` | Tenant-owned patient record with a generated `bigint` internal ID, `status`, optional `merged_into_patient_id`, and `unique (id, tenant_id)` for tenant-consistent composite foreign keys. |
| `patient_source_reference` | Restricted mapping from `patient` to `(tenant_id, source_system, issuing_scope, identifier_type, exact_lookup_token)`. Stores keyed HMAC-SHA256 lookup tokens, `lookup_key_id`, `numeric_equivalence_token` for leading-zero ambiguity detection, optional AES-256-GCM encrypted original identifier + `encryption_key_id`, and establishing provenance. |
| `patient_source_provenance` | Restricted idempotent audit log keyed by `(tenant_id, source_kind, source_reference_key)` recording every webhook message or `(upload_id, source_row_number)` observation. |
| `patient_identity_review` | Safe review queue (zero raw PHI or vendor IDs) for missing/invalid IDs, leading-zero ambiguity, pharmacy identifier mismatch, ambiguous/unverified scope, and conflicting mappings. |
| `source_rx_reference` | Existing restricted lookup for prescription and fill references, extended with tenant-consistent `patient_id` linkage and prescription-to-patient conflict checks. |

### Settled source identifier contract

- **Webhook prescription & eRx events** (`RxSaved`, `RxFiled`, `RxBilled`, `RxDelivery`, `DPVDone`, `RphVDone`, `ERxReceived`): carry `Patient.PatientNo` as a JSON string, top-level `RxNo` and `RefillNo` as JSON integers (where present), and `Pharmacy.NPINo` + `Pharmacy.NABP` without `PharmacyId`. `ERxReceived` omits top-level `Event` in the vendor guide and is detected from `ERxDetails`.
- **Webhook patient events** (`PatientCreated`, `PatientInfoUpdated`): carry numeric `PatientNo` at the JSON root and omit `Pharmacy`. Payer member IDs (`Insurance[].InsuranceID`) remain out of patient identity and general event projections and belong in the future coverage model.
- **Refills Due export**: carries `PATIENTNO`, `RXNO`, `NREFILL`, `TREFILLS`, and `RefDuedate` as tab-separated text cells.
- **Parser and equivalence rules**: `SourceIdentifierParser` accepts documented JSON integer and string forms plus TSV text cells, preserving exact text including leading zeros. `"00123"` and `"123"` produce distinct exact-match lookup tokens and are never auto-merged. When an all-digit leading-zero variant already exists in the same issuing scope, `PatientIdentityResolver` (and `SourceRxReferenceResolver` for `RXNO`/`NREFILL`) routes the incoming record to `patient_identity_review` (`LEADING_ZERO_AMBIGUITY`) until PrimeRx confirms representation rules.
- **Issuing scope & pharmacy checks**: Tenant, installation, and pharmacy come from `control_plane.source_integration_config`, never from untrusted payload strings. When `Pharmacy` is supplied on a webhook, `NPINo` and `NABP` are validated against `<tenant_schema>.pharmacy.npi` and `ncpdp`; mismatches quarantine to `PHARMACY_IDENTIFIER_MISMATCH`. Pilot default scope is pharmacy-local (`installation:<installation_key>:pharmacy:<pharmacy_key>`), switching to `installation:<installation_key>` only when shared multi-store numbering is confirmed.

### Key separation, rotation, and transactional resolution

- `PatientIdentifierKeyRing` uses separate versioned keyrings for HMAC-SHA256 exact/numeric-equivalence lookup tokens (`arx-patient-id-v1|...` length-prefixed encoding) and optional AES-256-GCM encryption (`AES/GCM/NoPadding` with AAD binding tenant, source system, issuing scope, and identifier type), compatible with AWS KMS HMAC and KMS envelope data keys. Startup fails if lookup and encryption share key IDs or key material.
- During lookup key rotation (`hmac-v1` → `hmac-v2`), `PatientIdentityResolver` evaluates active and retiring lookup keys under a transaction-scoped `pg_advisory_xact_lock` and upgrades `exact_lookup_token` and `lookup_key_id` in place (`KEY_ROTATED_MATCH`), preventing retries or concurrent arrivals from creating a second patient.
- Original vendor identifiers are encrypted only when `store_encrypted_patient_id = true` for an approved retrieval workflow; decryption requires `patient_identity.review.read` and writes an audit row to `control_plane.app_access_audit_event`.
- Both the restricted webhook slice (`PrimeRxRestrictedWebhookProcessor` + `PrimeRxCanonicalWebhookWriter`) and the report importer (`RefillsDueWorkflow`) call the same transactional `PatientIdentityResolver` and `SourceRxReferenceResolver`. Downstream `pharmacy_event`, `RefillsDueDashboardController`, `RefillReconciliationController` (`refill_queue.read` + `PharmacyAccessGuard`), and logs exclude raw vendor identifiers and patient PHI. [AWS KMS HMAC keys](https://docs.aws.amazon.com/kms/latest/developerguide/hmac.html) · [HHS de-identification guidance](https://www.hhs.gov/hipaa/for-professionals/special-topics/de-identification/index.html) · [ONC patient record matching](https://healthit.gov/standards-and-technology/patient-identity-and-patient-record-matching)

## PHI at the processor boundary

**Direction agreed on December 30, 2026. The logging fix is in a local commit.**

Use purpose-specific fields when the processor publishes downstream data. Future
patient and billing services can resolve approved operational values through the
restricted identity store. Analytics and dashboard reads use scoped aggregates and
opaque references where necessary. Restrict access to the raw webhook archive and
original report objects according to their approved purposes and retention rules.
Confirm the applicable business associate agreements, access controls, and audit
requirements before widening live patient-data intake. [HHS business associate guidance](https://www.hhs.gov/hipaa/for-professionals/privacy/guidance/business-associates/index.html) · [HHS Security Rule](https://www.hhs.gov/hipaa/for-professionals/security/laws-regulations/index.html)

The processor currently builds the raw archive before minimizing patient fields
for the processed queue. Its reviewed `main` logs the archive object, minimized
patient data, and some exception messages that can include input. Local commit
`cff4680` removes those payload logs and keeps safe diagnostics such as message
ID, exception class, and SQL state. It preserves archive writes and processed
queue publication. Malformed JSON is handled as a per-message failure. A local
PostgreSQL and SQS smoke test checked success and malformed, publish, and database
failures with synthetic payloads. Rollout and any review of earlier live logs
are pending. [Processor source before the fix](https://github.com/analyticalrx/primerx-processing-lambda-service/blob/ae595d99a519019710e3a03845f2f4ca532d3571/src/main/java/com/analyticalrx/PrimeRxSQSProcessor.java#L35-L64)

The proposed flow is to resolve the vendor identifier within the restricted
processor or import path, store approved operational fields, and publish the
internal reference with the event facts each consumer needs. Billing can resolve
approved identifiers and coverage details when assembling a claim. The dashboard
continues to read pharmacy-scoped counts and freshness.

## Refills Due reconciliation and dashboard

**Direction agreed on December 30, 2026. The first dashboard slice is local.**

Keep the report and webhook observations traceable to their inputs. Reconcile
them at the refill-cycle level using a verified fill reference within the same
tenant and pharmacy. The same patient can have several prescriptions and refill
cycles. Keep a reported due date and a webhook fulfillment event as separate
facts for the same cycle. An exact, recorded pickup can remove that cycle from
the due view. A billed claim alone leaves it due. [Refill worklist #102](https://github.com/analyticalrx/data-platform/issues/102)

| Data path | Storage and role |
| --- | --- |
| Webhook | Processor archives the original in `raw_payload_archive` and publishes the minimized envelope to SQS. The canonical model links `ingestion_event`, `source_rx_reference`, and `pharmacy_event`. Dev contains linked canonical records. The existing scheduler's end-to-end `RxBilled` write remains tracked in [#42](https://github.com/analyticalrx/data-platform/issues/42). |
| Report | Private S3 holds the original export. `control_plane.upload_receipt` records the source, status, and committed row count or safe error. `stg_primerx_refills_due` stores mapped rows by `(upload_id, source_row_number)`. The worker commits the rows and terminal receipt together. |
| Dashboard | The local backend adds `pharmacy.time_zone`, `stg_primerx_refills_due.reported_due_date`, and `stg_primerx_refills_due.verified_fill_reference_token`. Its endpoint reads the latest successfully processed report for each accessible pharmacy and excludes matching PrimeRx pickups observed by the request time. The response exposes aggregate counts and source freshness. |

Import keeps the date-only value as a calendar date. The dashboard computes
Today and Tomorrow in the pharmacy's configured IANA time zone. This Week
covers today through local Sunday, so the totals can overlap. An empty successful
report gives zero counts. A missing report or time zone gives unavailable
counts. A failed replacement leaves the last successful report visible.

The report importer currently omits `PATIENTNO`, `RXNO`, and `NREFILL` from its
staging projection. The verified fill token remains empty until the team maps
`RXNO` and confirms which cycle `NREFILL` refers to relative to webhook
`RefillNo`. Test the mapping with report and webhook examples for the same fill,
an adjacent cycle, and another pharmacy. Confirm a source for webhook-only due
dates before showing them. The Dev inspection found zero canonical events with
both a dispense date and days supply. A calculation from those
fields still needs validated input coverage.

The proposed operational `refill_queue_item` would use one verified fill per
tenant and pharmacy and link to both observations. Keep the source status,
staff decisions, and audit history so that a new report can update the due
date while preserving assignments and review history.

## Local implementation and handoff

These commits were verified locally as of December 30, 2026. Merge and deployment
are pending. The temporary checkout paths below are for this workstation
and may expire. The issue links and commit IDs carry the work history.

| Work | Local branch / commit | Location / Issue |
| --- | --- | --- |
| Patient identity & refill reconciliation foundation (stacked on #75 `0ce68ff` and #102 `425416d`) | `feature/patient-identity-refill-reconciliation` | `data-platform` (`database/manual-migrations/2026-12-30-patient-identity-and-refill-reconciliation.sql`) |
| [#75 Refills Due import](https://github.com/analyticalrx/data-platform/issues/75) | `7f88009` (cherry-picked as `0ce68ff`) | `/private/tmp/analyticalrx-issue-75.CujKxg` |
| [#91 Upload completion audit](https://github.com/analyticalrx/data-platform/issues/91) | `2ee0b90` | `/private/tmp/analyticalrx-issue-91.ivysLw` |
| [#102 Refills Due snapshot backend](https://github.com/analyticalrx/data-platform/issues/102), based on `7f88009` | `c14d627` (cherry-picked as `425416d`) | `/private/tmp/analyticalrx-refills-102.HKTliB/data-platform` |
| Refills Due dashboard UI | `370ec5e` | `/private/tmp/analyticalrx-refills-102.HKTliB/analyticalrx-ui` |
| Processor payload log removal | `cff4680` | `/private/tmp/primerx-processor-safe-logs.lhz5WP` |
| Processor Lambda alignment handoff (Sri M) | Open issue | [primerx-processing-lambda-service#7](https://github.com/analyticalrx/primerx-processing-lambda-service/issues/7) |
| Receiver Lambda alignment handoff (Sri M) | Open issue | [primerx-receiver-lambda-service#3](https://github.com/analyticalrx/primerx-receiver-lambda-service/issues/3) |

### Verification results (December 30, 2026)

- **Read-only Dev inspection (SSM tunnel on `localhost:5433`, `default_transaction_read_only=on`, closed after inspection)**:
  - Confirmed `tenant_analyticalrx_dev` currently holds 0 live PrimeRx webhooks (`raw_payload_archive` contains 1,407 `generated_ui_journey_v2` test fixtures, 447 `manual_report_reconstruction` rows with `originalWebhookUnavailable = true`, 42 `manual_ui_event_fixture` rows, and 30 legacy simulator rows).
  - Confirmed `stg_primerx_refills_due` has not yet had `2026-12-30-refills-due-dashboard.sql` or `2026-12-30-patient-identity-and-refill-reconciliation.sql` applied, and `stg_primerx_drug_dispensed` has 0 `RXNO` overlaps with `source_rx_reference`.
- **Isolated local PostgreSQL & unit test suite (`./mvnw -o test -Dtest='!DataplatformApplicationTests'`)**:
  - **29 tests run, 0 failures, 0 errors, 0 skipped**:
    - `PatientIdentityAndRefillReconciliationIntegrationTest` (7/7 passing on ephemeral `initdb`/`pg_ctl` PostgreSQL with `tenant_analyticalrx_dev` and `tenant_beta_test` schemas):
      1. Same patient arriving webhook-first (`RxBilled` string `Patient.PatientNo`, `PatientCreated` root numeric `PatientNo`, then report) and report-first (report then `RxSaved`) resolves to one patient and one `verified_fill_reference_token`.
      2. 8 concurrent webhook + report threads and idempotent replays create 1 `patient`, 1 `patient_source_reference`, preserve all provenance rows, survive `hmac-v1` → `hmac-v2` lookup key rotation in place, and audit encrypted original identifier retrieval.
      3. Identical `PatientNo` across tenants and across pharmacy-local issuing scopes stay independent; cross-tenant composite FK writes fail at PostgreSQL constraint level.
      4. One patient with two prescriptions and adjacent refill cycles produces separate `verified_fill_reference_token` values while sharing `prescription_reference_token` per Rx; an `UNCONFIRMED` pharmacy resolves `patient_id` while leaving `verified_fill_reference_token` null.
      5. Missing IDs, leading-zero differences (`"123"` vs `"00123"`, `"456"` vs `"00456"`, `"08500123"` vs `"8500123"`), disputed mappings (`status = 'conflict'`), prescription-to-patient conflicts, and `Pharmacy.NPINo` mismatches route to `patient_identity_review` without auto-linking.
      6. Confirmed pickup (`fulfillment_picked_up`) removes only its matched fill from `RefillsDueDashboardRepository` and `RefillReconciliationService`; `RxBilled` (`claim_billed`), `RxDelivery` (`fulfillment_delivery`), and `RxShipped` (`fulfillment_shipped`) retain their meanings and leave the refill due.
      7. Unauthorized tenant, unassigned pharmacy, and unpermitted roles (`BOOKKEEPER`, `TENANT_ADMIN`) are denied; Logback capture and JSON serialization checks confirm zero raw `PatientNo`, `RxNo`, names, DOBs, member IDs, SSNs, notes, or SIGs appear in minimized envelopes, logs, dashboard responses, or reconciliation responses.
    - Unit tests: `SourceIdentifierParserTest` (4), `PatientIdentifierKeyRingTest` (2), `PharmacyAccessGuardTest` (4), `DashboardServiceTest` (5), `RefillsDueWorkflowTest` (4), `TaskServiceTest` (3).

### Exact blockers before enabling real correlation in Dev/Staging

1. **High-priority PrimeInterface URL & auth contract (open with PrimeRx)**: Confirm whether PrimeInterface supports a distinct webhook URL per pharmacy location (best case: `source_integration_config.pharmacy_key` non-null) or only one shared URL per multi-store server (worst case: `source_integration_config.pharmacy_key` null, resolving pharmacies via verified `Pharmacy.NPINo`/`NABP` and routing pharmacy-less `PatientCreated`/`PatientInfoUpdated` to `AMBIGUOUS_ISSUING_SCOPE` unless `INSTALLATION` numbering is confirmed). Confirmed: PrimeRx supports custom auth headers; confirm exact header/signing format, expected `200`/`202` response, timeout, and retry behavior.
2. **Unconfirmed `NREFILL` vs. `RefillNo` cycle mapping**: Obtain paired live PrimeRx webhook (`RxSaved`/`RxBilled`) and Refills Due export examples from the same pilot pharmacy (same fill, adjacent refill cycle, and another store) to confirm whether `NREFILL` represents the last dispensed fill (`NREFILL_PLUS_ONE_EQUALS_REFILL_NO`), upcoming fill (`NREFILL_EQUALS_REFILL_NO`), or remaining refills. Until confirmed, keep `control_plane.source_integration_config.refill_cycle_mapping = 'UNCONFIRMED'` so automatic fill linking stays disabled for live rows.
3. **Unconfirmed pilot `PatientNo` numbering authority and leading-zero rule**: Confirm with PrimeRx whether multi-store pilot pharmacies share one `PatientNo` sequence (`INSTALLATION`) or assign numbers per store (`PHARMACY`, current safe default), and confirm whether leading zeros can differ between exports and webhooks.
4. **Lambda pipeline alignment**: Complete [primerx-receiver-lambda-service#3](https://github.com/analyticalrx/primerx-receiver-lambda-service/issues/3) (`meta.integrationKey`, `ERxReceived` detection, null/malformed guards, PHI-safe error logs) and [primerx-processing-lambda-service#7](https://github.com/analyticalrx/primerx-processing-lambda-service/issues/7) (guide shapes without `PharmacyId`, root `PatientCreated`/`PatientInfoUpdated`, pre-minimization identity resolution, full PHI stripping, archive-before-publish concurrency fix, and safe logging from `cff4680`), plus wire `data-platform#42` scheduler consumption.
5. **Managed keys, governance, and migrations**: Provision separate AWS KMS HMAC lookup and AES-256-GCM encryption keys, confirm BAA/retention/break-glass retrieval rules, apply `2026-12-30-refills-due-dashboard.sql` and `2026-12-30-patient-identity-and-refill-reconciliation.sql` to the target environment, and configure each pilot pharmacy's `time_zone` and `source_integration_config`. [Staging artifacts #107](https://github.com/analyticalrx/data-platform/issues/107)

---

## V2 Core Schema Rollout & Processed-Webhook Scheduler (January 1, 2027)

### Architectural decisions locked

1. **V2 3-schema + `FORCE ROW LEVEL SECURITY` applied to Dev RDS (`analyticalrx`)**:
   - Applied [apply-v2-core-to-existing-dev.sql](../database/v2-core-schema/apply-v2-core-to-existing-dev.sql) transactionally (dry-run `ROLLBACK`, then `COMMIT`, recorded in commit `5439e65`).
   - Created `app` (9 safe canonical tables) and `restricted` (4 PHI/raw-archive tables), all with `updated_at` triggers and `FORCE ROW LEVEL SECURITY` (`tenant_id = control_plane.current_tenant_id()`).
   - Seeded `app.pharmacy` from `tenant_analyticalrx_dev.pharmacy` (4 Dev stores) and left all `tenant_analyticalrx_dev.stg_primerx_*` report staging tables and `control_plane.upload_receipt` untouched.
   - Bound `analyticalrx_data_platform_password_rw` -> `arx_api_rw` (`app.*` only; verified fail-closed RLS and `permission denied for schema restricted`) and `analyticalrx_app_rw` -> `arx_ingestion_rw` (`app.*` + `restricted.*`).
2. **`data-platform` owns internal `patient.id` and `fill_reference_token` generation**:
   - Rather than duplicating `PatientIdentifierKeyRing` and identity resolution inside the Processor Lambda, `data-platform` remains the single identity authority for webhooks, report uploads, and future SFTP/bulk imports.
   - Current end-to-end flow: `API Gateway -> Receiver Lambda -> Intake SQS -> Processor Lambda (archives raw JSON + strips PHI -> Processed SQS) -> data-platform ProcessedWebhookScheduler -> V2 app.* + restricted.*`.
   - `ProcessedWebhookMessageProcessor` reads the archived raw payload from `restricted.raw_payload_archive` by `message_id` (or archives the SQS body directly if the Processor Lambda is ever removed), sets `set_config('app.tenant_id', ?, true)`, resolves `app.patient.id` and `fill_reference_token`, writes idempotent canonical rows (`app.drug`, `app.ingestion_event`, `app.pharmacy_event`, `app.prescription_fill`), and deletes the SQS message only after DB commit.
3. **Lambda fixes completed locally (not yet deployed to AWS)**:
   - `primerx-receiver-lambda-service` (`fix/guide-validation-auth-and-safe-logs`, `48c8814`): `"PrimeRx:<integrationKey>"`, custom auth header, null/malformed guards, `ERxReceived` detection, PHI-safe logs. Verified 9/9 guide fixtures + 7 negative cases.
   - `primerx-processing-lambda-service` (`fix/guide-routing-and-phi-minimization`, `2f10f54`): allowlist PHI stripping on inner `payload`, root patient events, `ERxReceived` routing, trusted NPI/NABP check, archive-before-publish `ON CONFLICT DO NOTHING`, PHI-safe logs. Verified 9/9 guide fixtures locally and on rolled-back AWS Dev RDS.

### Verification results (January 1, 2027)

- **Isolated PostgreSQL & unit test suite (`./mvnw -o test -Dtest='!DataplatformApplicationTests'`)**: **36 tests run, 0 failures, 0 errors, 0 skipped**:
  - `ProcessedWebhookSchedulerIntegrationTest` (3/3 passing on ephemeral PostgreSQL running V2 migrations and `arx_ingestion_rw` `NOBYPASSRLS`):
    1. Polls PHI-stripped `RxBilled` message from mock SQS, loads archived raw payload from `restricted.raw_payload_archive`, resolves `app.patient.id` + `fill_reference_token`, writes `app.ingestion_event`/`app.pharmacy_event`/`app.prescription_fill`, deletes SQS message after commit; idempotent redelivery creates zero duplicates; subsequent `RxPickedUp` matches the same `patient_id` and updates `app.prescription_fill.picked_up_flag = true`.
    2. Failed message (unknown `integrationKey`) rolls back and is NOT deleted from SQS so visibility retry/DLQ handles it.
    3. Direct intake fallback (un-archived `PatientCreated` message) archives into `restricted.raw_payload_archive`, resolves `app.patient.id`, writes `app.ingestion_event`, and deletes the SQS message.
  - `V2CoreSchemaRlsVerificationTest` (4/4), `PatientIdentityAndRefillReconciliationIntegrationTest` (7/7), plus 22 unit tests.

---

## Live AWS Dev Deployment, ECS Fargate Spot & V2 Dashboard Wiring (January 1, 2027)

### Deployed AWS Dev Stack (`us-east-1`)
- **Lambdas**: Deployed `primeRx-webhook-receiver` (`fix/guide-validation-auth-and-safe-logs`) and `primeRx-webhook-processor` (`fix/guide-routing-and-phi-minimization`, `DB_SCHEMA=restricted`).
- **ECS Fargate Spot (`data-platform-dev`)**: Built `linux/arm64` OCI image via `jib-maven-plugin`, pushed to ECR `209556026827.dkr.ecr.us-east-1.amazonaws.com/analyticalrx/data-platform-dev:latest`, and deployed on ECS cluster `analyticalrx-dev` (`0.25 vCPU`, `1024 MiB`, `ARM64`, `FARGATE_SPOT`, no ALB/NAT — ~$3–$4/mo).
- **Dedicated DB Role Separation**: Created password-authenticated `analyticalrx_ingestion_password_rw` (`arx_ingestion_rw`, `NOBYPASSRLS`) in Secrets Manager for `IngestionDataSourceConfiguration`, keeping the user-facing REST API pool isolated on `analyticalrx_data_platform_password_rw` (`arx_api_rw`).
- **Private SQS VPC Endpoint**: Authorized `sg-00ac2d0fbdfc67f21` (Fargate) on `vpce-01e1ffa9c5841c93f` (`sg-0e4743adda6d76cce:443`) and RDS (`sg-0baa533faee336e7b:5432`).
- **V2 Dashboard APIs & UI Wiring**: Migrated `PharmacyRepository`, `DashboardRepository`, `RefillsDueDashboardRepository`, and `RefillReconciliationService` to V2 `app.*` via `TenantRlsContext`; added `app.payer`/`app.event_payment` writes, `/api/v1/dashboards/{pharmacist,finance,top-drugs}`, and additive columns (`reported_due_date`, `verified_fill_reference_token`) on `tenant_analyticalrx_dev.stg_primerx_refills_due` (550 rows intact). Wired `analyticalrx-ui` (`feature/v2-dashboards-wiring`) via `/api/dashboards/[dashboard]`.

### End-to-End Verification Results
- **Unit & isolated PostgreSQL tests (`data-platform`)**: **37/37 passing** (including `V2DashboardApiIntegrationTest` under `arx_api_rw` + `FORCE ROW LEVEL SECURITY`).
- **Frontend verification (`analyticalrx-ui`)**: `tsc --noEmit` (0 errors), `npm test` (**22/22 passing**), `next build` (clean).
- **100% Cloud-Only Live AWS E2E**: Sent `RxBilled` (with `RxPayRecords`) + `RxPickedUp` to live API Gateway (`POST /webhook/{sourceId}`) with zero local backend running; ECS Fargate Spot consumed both from `PrimeRx-Processed-Events` automatically, populating all 13 V2 tables (`app.patient=1`, `app.payer=1`, `app.event_payment=1`, `app.prescription_fill=1` with `picked_up_flag=true`, `0` review conflicts, `0` messages remaining on SQS).
- **Live Next.js -> Spring Boot -> Dev RDS V2 check**: Verified `HTTP 200 OK` on `/api/dashboards/owner`, `/api/dashboards/finance`, `/api/dashboards/top-drugs`, and `/api/dashboards/refills-due` returning real V2 KPIs (`totalRxCount=8`, `totalRevenue=$930.65`, `topDrugs=6`, `topPayers=1`).
