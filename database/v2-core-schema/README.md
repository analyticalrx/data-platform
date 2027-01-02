# V2 Core Ingestion Database Design (3-Schema + PostgreSQL RLS)

This directory contains the Flyway-ready **V2 core ingestion schema** designed to
support 15+ production tenants cleanly without per-tenant schema drift. Report
staging tables are intentionally left out of this core baseline and can be added
later as `V4__...` once each report's minimized projection is finalized.

## Files

| Migration | Contents |
| --- | --- |
| [V1__control_plane_core.sql](V1__control_plane_core.sql) | `control_plane` schema, `set_updated_at()` trigger helper, fail-closed `current_tenant_id()` RLS helper, `tenant_registry`, `app_user`, RBAC tables, audit tables, and baseline role/permission seeds. |
| [V2__app_and_restricted_core.sql](V2__app_and_restricted_core.sql) | Shared `app` schema (`pharmacy`, `patient`, `drug`, `payer`, `patient_identity_review`, `ingestion_event`, `pharmacy_event`, `event_payment`, `prescription_fill`), `restricted` schema (`raw_payload_archive`, `patient_source_reference`, `patient_source_provenance`, `source_rx_reference`), real cross-schema FKs from `control_plane` to `app.pharmacy`, column-scoped `ON DELETE SET NULL` archive retention FKs, hot-path partial indexes, and `updated_at` triggers. |
| [V3__rls_policies_and_roles.sql](V3__rls_policies_and_roles.sql) | `ENABLE` + `FORCE ROW LEVEL SECURITY` on every table in `app` and `restricted`, plus least-privilege `NOBYPASSRLS` runtime roles (`arx_auth_rw`, `arx_api_rw`, `arx_ingestion_rw`). |

## Core Ingestion ER Diagram

```mermaid
erDiagram
    TENANT_REGISTRY ||--o{ PHARMACY : "owns"
    TENANT_REGISTRY ||--o{ SOURCE_INTEGRATION_CONFIG : "routes"
    PHARMACY ||--o{ USER_PHARMACY_ACCESS : "real FK"
    PHARMACY ||--o{ SOURCE_INTEGRATION_CONFIG : "real FK"
    TENANT_REGISTRY ||--o{ PATIENT : "owns"

    PATIENT ||--o{ PATIENT_SOURCE_REFERENCE : "restricted HMAC lookup"
    PATIENT ||--o{ SOURCE_RX_REFERENCE : "restricted Rx/fill link"
    PATIENT ||--o{ INGESTION_EVENT : "internal patient_id"
    PATIENT ||--o{ PRESCRIPTION_FILL : "current fill state"

    RAW_PAYLOAD_ARCHIVE ||--o{ INGESTION_EVENT : "ON DELETE SET NULL"
    SOURCE_RX_REFERENCE ||--o{ INGESTION_EVENT : "links"
    INGESTION_EVENT ||--o| PHARMACY_EVENT : "produces"
    PHARMACY_EVENT ||--o{ EVENT_PAYMENT : "payments"
    PHARMACY_EVENT ||--o{ PRESCRIPTION_FILL : "latest event"
    DRUG ||--o{ PHARMACY_EVENT : "medication"
    DRUG ||--o{ PRESCRIPTION_FILL : "medication"
    PAYER ||--o{ EVENT_PAYMENT : "insurance payer"
```

## Runtime Usage Contract (Spring Boot & Processor Lambda)

Every request or SQS message handler sets the transaction-scoped tenant context
once at transaction start (never interpolated into SQL strings):

```sql
SELECT set_config('app.tenant_id', :tenantIdText, true);
```

- **Fail-closed guarantee:** If `app.tenant_id` is unset, `control_plane.current_tenant_id()` returns `NULL`, so PostgreSQL RLS returns `0` rows on `SELECT` and rejects `INSERT`/`UPDATE`/`DELETE`.
- **Role isolation:**
  - `arx_api_rw` (dashboards & operational APIs) has **no `USAGE`** on `restricted` and **no access** to `control_plane.app_user`.
  - `arx_ingestion_rw` (processor Lambda & canonical writers) can write `restricted.*` and `app.*`, and has **no access** to `control_plane.app_user` or `user_role`.
  - `arx_auth_rw` handles login, RBAC lookups, and audit writes in `control_plane`.
- **30-day PHI retention purge:** Deleting expired rows from `restricted.raw_payload_archive` automatically nulls only the archive pointer column (`ON DELETE SET NULL (raw_payload_archive_id)`) while keeping `tenant_id`, `app.ingestion_event`, `app.pharmacy_event`, and `restricted.patient_source_reference` intact.

## Verification

Verified on an isolated PostgreSQL cluster via
[V2CoreSchemaRlsVerificationTest.java](../../src/test/java/com/analyticalrx/dataplatform/database/V2CoreSchemaRlsVerificationTest.java)
(4/4 passing): fail-closed RLS, cross-tenant read/write denial, `arx_api_rw` vs.
`arx_ingestion_rw` privilege boundaries, 30-day raw archive purge, nullable
`source_pharmacy_id` coexistence, cross-schema FK enforcement, and `updated_at`
triggers.
