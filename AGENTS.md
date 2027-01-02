# Data Platform coding guidelines

These guidelines apply to every feature and code change in the Data Platform repository.

- Start with a working implementation that is easy to read, understand, and debug.
- Use descriptive names and straightforward control flow. Use additional lines when they make each step clearer.
- Add performance optimizations when a concrete need justifies the extra complexity.

## Architecture & Implementation Decisions (Active)

Keep these locked decisions in mind when modifying or extending the Data Platform or its ingestion pipeline:

1. **V2 3-Schema + PostgreSQL `FORCE ROW LEVEL SECURITY` Core Model (applied to Dev RDS `analyticalrx`)**:
   - `control_plane` — non-PHI platform metadata (`tenant_registry`, `app_user`, RBAC, `upload_receipt`, `source_integration_config`).
   - `app` — safe canonical operational & analytics tables (`pharmacy`, `patient`, `drug`, `payer`, `patient_identity_review`, `ingestion_event`, `pharmacy_event`, `event_payment`, `prescription_fill`), all protected by `FORCE ROW LEVEL SECURITY` (`tenant_id = control_plane.current_tenant_id()`).
   - `restricted` — PHI-sensitive & raw archive tables (`raw_payload_archive`, `patient_source_reference`, `patient_source_provenance`, `source_rx_reference`), also protected by `FORCE ROW LEVEL SECURITY`.
   - Every tenant-scoped DB transaction against `app.*` or `restricted.*` **must** set transaction-local RLS context (`SELECT set_config('app.tenant_id', ?, true)`). Unset `app.tenant_id` fails closed (returns 0 rows).
   - Existing `tenant_analyticalrx_dev.stg_primerx_*` report staging tables and `control_plane.upload_receipt` are preserved untouched until report staging is explicitly migrated.

2. **Database Role Separation**:
   - `arx_api_rw` (bound to `analyticalrx_data_platform_password_rw`) — user-facing REST API role; read/write access to safe `app.*` only, **zero** access to `restricted.*`.
   - `arx_ingestion_rw` (bound to `analyticalrx_app_rw` for RDS IAM auth and `analyticalrx_ingestion_password_rw` for ECS password auth) — ingestion/background worker role; access to `app.*` + `restricted.*` under RLS.
   - `IngestionDataSourceConfiguration` configures an optional dedicated `ingestionJdbcTemplate` / `ingestionTransactionTemplate` (`INGESTION_DB_JDBC_URL`, `INGESTION_DB_USERNAME`, `INGESTION_DB_PASSWORD`) so background webhook workers use `arx_ingestion_rw` while all REST API endpoints stay isolated on `arx_api_rw`.

3. **Webhook Ingestion Pipeline & Ownership of Patient Identity**:
   - **Flow**: `API Gateway -> Receiver Lambda -> Intake SQS -> Processor Lambda (archives raw payload in restricted.raw_payload_archive + strips PHI -> Processed SQS) -> data-platform ProcessedWebhookScheduler -> V2 app.* + restricted.*`.
   - **`data-platform` owns internal `patient.id` and `fill_reference_token` generation** (NOT the Processor Lambda), so webhooks, report uploads (`RefillsDueWorkflow`), and future SFTP/bulk imports all share one `PatientIdentifierKeyRing` and one identity resolver.
   - `ProcessedWebhookScheduler` (`com.analyticalrx.dataplatform.webhook`) polls the Processed SQS queue, reads the matching raw payload from `restricted.raw_payload_archive` by `message_id` (falling back to archiving the incoming message directly if the Processor Lambda is ever removed), resolves `app.patient.id` + `fill_reference_token`, writes V2 canonical rows (`app.ingestion_event`, `app.pharmacy_event`, `app.drug`, `app.payer`, `app.event_payment`, `app.prescription_fill`), and deletes the SQS message **only after DB commit**.

4. **V2 Dashboard APIs & Runtime Hosting**:
   - `TenantRlsContext` (`app.schema.v2-enabled=true`) wraps tenant-scoped API reads (`PharmacyRepository`, `DashboardRepository`, `RefillsDueDashboardRepository`, `RefillReconciliationService`) in `SELECT set_config('app.tenant_id', ?, true)` against `app.*` while keeping `stg_primerx_*` report staging tables in `tenant_analyticalrx_dev.*`.
   - Role dashboard endpoints (`/api/v1/dashboards/{owner,store-manager,pharmacist,finance,top-drugs,refills-due}`) expose safe aggregate KPIs only (Rx volume, picked-up vs. not-picked-up, revenue, insurance paid vs. patient copay, refills due, top drugs, top payers, open identity reviews) — never raw `PatientNo`, `RxNo`, `RefillNo`, or PHI.
   - Dev container image (`linux/arm64`) is built via `jib-maven-plugin` (or multi-stage `Dockerfile`), pushed to ECR (`analyticalrx/data-platform-dev`), and deployed on **AWS ECS Fargate Spot** (`analyticalrx-dev` / `data-platform-dev`, `0.25 vCPU`, `1 GB`, `ARM64`, no ALB/NAT).

5. **PHI, Identifiers, and Safe Logging**:
   - Preserve vendor identifiers (`PatientNo`, `RxNo`, `RefillNo`) as exact text (including leading zeros); route leading-zero conflicts (`"00123"` vs `"123"`), missing IDs, and pharmacy mismatches to `app.patient_identity_review`.
   - Never log raw webhook bodies, raw patient/Rx identifiers, credentials, or Jackson parse error messages that can echo source JSON.
   - Keep `control_plane.source_integration_config.refill_cycle_mapping = 'UNCONFIRMED'` until paired live PrimeRx webhook + Refills Due exports confirm `NREFILL` vs `RefillNo`.

6. **Receiver & Processor Lambda Integration Contract**:
   - Receiver Lambda parses `"PrimeRx:<integrationKey>"` (`meta.source` + `meta.integrationKey`), supports optional custom auth header (`WEBHOOK_AUTH_HEADER`/`WEBHOOK_AUTH_TOKEN`), handles `ERxReceived` from `ERxDetails`, and returns HTTP `200` by default.
   - Processor Lambda validates `Pharmacy.NPINo`/`NABP`, handles root-level `PatientCreated`/`PatientInfoUpdated` without `Pharmacy`, archives into `restricted.raw_payload_archive` under RLS (`DB_SCHEMA=restricted`) before publishing (`ON CONFLICT DO NOTHING`), forwards `meta.messageId`, and uses allowlist PHI stripping on the inner `payload`.
   - See `docs/architecture-decisions.md` for full rationale, test results, and open PrimeRx questions.
