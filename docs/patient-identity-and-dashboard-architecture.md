# Patient Identity, Refill Reconciliation, and Dashboard Architecture

This guide explains how PrimeRx webhooks and Refills Due reports join to the same
internal patient and refill cycle, where PHI and raw identifiers stop, and what
each dashboard or operational API reads.

## 1. End-to-End Flow and Trust Boundaries

```mermaid
flowchart LR
    subgraph Sources["External PrimeRx Sources"]
        WH["PrimeRx Webhook\nRxSaved, RxBilled, PatientCreated,\nERxReceived, WorkflowTransition"]
        RPT["Refills Due Export (.xls)\nPATIENTNO, RXNO, NREFILL,\nNDC, RefDuedate"]
    end

    subgraph Restricted["Restricted Ingestion Boundary (PHI & Raw IDs Allowed Here Only)"]
        CFG["control_plane.source_integration_config\ntenant_id, installation_key,\nPHARMACY vs INSTALLATION scope,\nrefill_cycle_mapping"]
        ARCH["raw_payload_archive\nOriginal webhook JSON"]
        PRES["PatientIdentityResolver\nKeyed HMAC-SHA256 lookup\n+ pg_advisory_xact_lock"]
        RXRES["SourceRxReferenceResolver\nRxNo + RefillNo -> opaque tokens"]
        REV["patient_identity_review\nMissing, leading-zero,\nmismatched NPI/NABP, conflicts"]
    end

    subgraph IdentityStore["Restricted Identity & Reference Tables"]
        PAT["patient\nGenerated bigint patient.id"]
        PSR["patient_source_reference\nHMAC exact_lookup_token\n+ optional AES-GCM ciphertext"]
        SRX["source_rx_reference\npatient_id, rx_no, refill_no,\nprescription_reference_token,\nfill_reference_token"]
    end

    subgraph SafeStore["Safe Operational & Canonical Tables (No Raw PHI / Raw IDs)"]
        ING["ingestion_event\npatient_id, source_rx_reference_id"]
        PE["pharmacy_event\ncanonical_event_type,\nfill_reference_token, dates, counts"]
        STG["stg_primerx_refills_due\npatient_id, reported_due_date,\nverified_fill_reference_token"]
    end

    subgraph APIs["RBAC-Guarded APIs & Dashboards"]
        D1["Owner & Store Manager Dashboards\n/api/v1/dashboards/owner\n/api/v1/dashboards/store-manager"]
        D2["Refills Due Snapshot Dashboard\n/api/v1/dashboards/refills-due"]
        D3["Operational Refill Reconciliation\n/api/v1/pharmacies/{key}/refills-due/reconciliation"]
    end

    WH --> CFG
    RPT --> CFG
    WH --> ARCH
    CFG --> PRES
    CFG --> RXRES
    PRES --> PAT
    PRES --> PSR
    PRES --> REV
    RXRES --> SRX
    RXRES --> REV

    PAT -. "internal patient_id" .-> ING
    PAT -. "internal patient_id" .-> STG
    SRX -. "opaque fill_reference_token" .-> PE
    SRX -. "verified_fill_reference_token" .-> STG

    PE --> D1
    PE --> D2
    STG --> D2
    PE --> D3
    STG --> D3
```

## 2. How Patient Identity and Fill Matching Stay Separate

One patient can have multiple prescriptions and multiple refill cycles. Patient
identity and fill reconciliation are therefore two separate links:

```mermaid
erDiagram
    PATIENT ||--o{ PATIENT_SOURCE_REFERENCE : "mapped by HMAC lookup"
    PATIENT ||--o{ SOURCE_RX_REFERENCE : "owns prescriptions"
    PATIENT ||--o{ INGESTION_EVENT : "links PatientCreated & Rx events"
    PATIENT ||--o{ STG_PRIMERX_REFILLS_DUE : "links due report rows"
    SOURCE_RX_REFERENCE ||--o{ PHARMACY_EVENT : "joined by fill_reference_token"
    SOURCE_RX_REFERENCE ||--o{ STG_PRIMERX_REFILLS_DUE : "joined by verified_fill_reference_token"

    PATIENT {
        bigint id PK
        bigint tenant_id UK
        text status
    }

    PATIENT_SOURCE_REFERENCE {
        bigint id PK
        bigint tenant_id FK
        bigint patient_id FK
        text issuing_scope
        text exact_lookup_token UK
        text lookup_key_id
        bytea encrypted_source_identifier
    }

    SOURCE_RX_REFERENCE {
        bigint id PK
        bigint tenant_id FK
        bigint pharmacy_id FK
        bigint patient_id FK
        text rx_no
        text refill_no
        text prescription_reference_token
        text fill_reference_token UK
    }

    PHARMACY_EVENT {
        bigint id PK
        bigint tenant_id FK
        bigint pharmacy_id FK
        text canonical_event_type
        text fill_reference_token
        timestamptz date_picked_up
    }

    STG_PRIMERX_REFILLS_DUE {
        bigint upload_id PK
        bigint source_row_number PK
        bigint tenant_id FK
        text pharmacy_key FK
        bigint patient_id FK
        date reported_due_date
        text verified_fill_reference_token FK
    }
```

### Key identity rules

1. **One stable internal ID per tenant (`patient.id`)**: Generated `bigint` owned by one tenant. Every child table enforces tenant consistency with a composite foreign key `(patient_id, tenant_id)`.
2. **Exact text preserved**: Both JSON integers (`PatientCreated.PatientNo: 130`, `RxNo: 2926174`) and strings (`Patient.PatientNo: "00123"`, TSV `PATIENTNO`) are stored/hashed as exact text. `"00123"` and `"123"` are distinct; if one arrives when the other already exists in the same issuing scope, it routes to `patient_identity_review` (`LEADING_ZERO_AMBIGUITY`) instead of auto-merging.
3. **Keyed lookup separate from encryption**: Exact matching uses HMAC-SHA256 (`lookup_key_id`, rotatable in place under `pg_advisory_xact_lock`). Original vendor IDs are encrypted with a separate AES-256-GCM key only when an approved retrieval workflow enables `store_encrypted_patient_id = true`, and every decryption is audited in `control_plane.app_access_audit_event`.
4. **Trusted scope resolution**: Tenant, installation, and pharmacy come from `control_plane.source_integration_config`, verified against `Pharmacy.NPINo` and `Pharmacy.NABP` when supplied. Patient events that omit `Pharmacy` still resolve on single-pharmacy or verified installation-scoped bindings.

## 3. How the Dashboards and Operational APIs Work

| Surface | Endpoint | Reads From | Required Access | What It Returns | What It Never Exposes |
| --- | --- | --- | --- | --- | --- |
| **Owner / Store Manager Dashboard** | `GET /api/v1/dashboards/owner`<br>`GET /api/v1/dashboards/store-manager` | `pharmacy_event`, `task` | `dashboard.owner.read` or `dashboard.store_manager.read` + pharmacy scope | Event volume counts (total, billed, rejected, reversed), daily trend, task counts, freshness | `patient_id`, `fill_reference_token`, raw IDs, PHI |
| **Refills Due Snapshot Dashboard** | `GET /api/v1/dashboards/refills-due` | Latest `PROCESSED` `stg_primerx_refills_due` + `pharmacy_event` pickups | `dashboard.{owner,store_manager,pharmacist,technician}.read` + pharmacy scope | Pharmacy-local `today`, `tomorrow`, `thisWeek` counts (`pharmacy.time_zone`) and upload timestamp | `patient_id`, `fill_reference_token`, raw IDs, PHI |
| **Refill Reconciliation Queue** | `GET /api/v1/pharmacies/{pharmacyKey}/refills-due/reconciliation` | Latest `PROCESSED` `stg_primerx_refills_due` joined to `pharmacy_event` | `refill_queue.read` + `PharmacyAccessGuard` | `internalPatientId`, opaque `verifiedFillReferenceToken`, `ndc`, `quantity`, `daysSupply`, `dueDate`, `observedCanonicalEvents`, `pickedUp`, `due` | Raw `PatientNo`, `RxNo`, `RefillNo`, names, DOBs, member IDs, notes/SIG |

### Refill due vs. fulfillment status

- The **Refills Due report** supplies `reported_due_date` (`RefDuedate`).
- **Billing (`claim_billed`), delivery (`fulfillment_delivery`), and shipping (`fulfillment_shipped`)** events are recorded as separate facts on `pharmacy_event` and **leave the refill due**.
- Only a confirmed **pickup (`fulfillment_picked_up`, `date_picked_up <= asOf`)** for the **same tenant, pharmacy, and `verified_fill_reference_token`** removes that specific refill cycle from the due counts, leaving other prescriptions and adjacent refill cycles for the same patient due.

## 4. Open PrimeRx Confirmations Before Enabling Live Auto-Linking

The internal design is settled and tested end-to-end on synthetic data. Two vendor-side facts must still be confirmed with paired pilot samples before enabling automatic live correlation:

1. **Pilot `PatientNo` numbering authority & leading zeros**: Confirm whether multi-store groups share one `PatientNo` sequence (`INSTALLATION`) or number per pharmacy (`PHARMACY`, current safe default), and whether leading zeros are ever significant.
2. **`NREFILL` vs. `RefillNo` cycle mapping**: Confirm whether the Refills Due export's `NREFILL` represents the last dispensed fill (`RefillNo = NREFILL + 1`) or the upcoming fill (`RefillNo = NREFILL`). Until confirmed, `refill_cycle_mapping` stays `UNCONFIRMED`, so `patient_id` still resolves while `verified_fill_reference_token` remains null on live report imports.
