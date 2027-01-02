package com.analyticalrx.dataplatform.reconciliation;

import com.analyticalrx.dataplatform.auth.access.TenantSchemaResolver;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;

/**
 * Persists PHI-minimized webhook envelopes idempotently into canonical ingestion_event
 * and pharmacy_event tables.
 */
@Service
public class PrimeRxCanonicalWebhookWriter {

    public record CanonicalWriteResult(
            long ingestionEventId,
            Long pharmacyEventId,
            boolean duplicate
    ) {
    }

    private final JdbcTemplate jdbc;
    private final TenantSchemaResolver tenantSchemas;

    public PrimeRxCanonicalWebhookWriter(JdbcTemplate jdbc, TenantSchemaResolver tenantSchemas) {
        this.jdbc = jdbc;
        this.tenantSchemas = tenantSchemas;
    }

    @Transactional(propagation = Propagation.REQUIRED)
    public CanonicalWriteResult writeCanonicalEvent(MinimizedWebhookEnvelope envelope) {
        Objects.requireNonNull(envelope, "envelope is required");
        String schema = tenantSchemas.findActiveSchemaName(envelope.tenantId());

        List<Long> existingIngestion = jdbc.queryForList(
                """
                select id from %s.ingestion_event
                where tenant_id = ? and source_system = ? and idempotency_key = ?
                """.formatted(schema),
                Long.class,
                envelope.tenantId(),
                envelope.sourceSystem(),
                envelope.idempotencyKey()
        );
        if (!existingIngestion.isEmpty()) {
            long ingestionId = existingIngestion.getFirst();
            List<Long> existingPharmacyEvents = jdbc.queryForList(
                    "select id from %s.pharmacy_event where ingestion_event_id = ?".formatted(schema),
                    Long.class,
                    ingestionId
            );
            Long existingEventId = existingPharmacyEvents.isEmpty() ? null : existingPharmacyEvents.getFirst();
            return new CanonicalWriteResult(ingestionId, existingEventId, true);
        }

        Long drugId = upsertDrugIfPresent(schema, envelope);

        String insertIngestionSql = """
                insert into %s.ingestion_event (
                    tenant_id, pharmacy_id, patient_id, source_system, source_event_id,
                    source_event_type, receiver_request_id, idempotency_key,
                    source_rx_reference_id, raw_payload_archive_id, received_at,
                    processed_at, status, phi_suppression_status
                )
                values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, now(), 'processed', 'suppressed')
                on conflict (tenant_id, source_system, idempotency_key)
                do update set updated_at = %s.ingestion_event.updated_at
                returning id
                """.formatted(schema, schema);

        Long ingestionEventId = jdbc.queryForObject(
                insertIngestionSql,
                Long.class,
                envelope.tenantId(),
                envelope.pharmacyId(),
                envelope.internalPatientId(),
                envelope.sourceSystem(),
                envelope.messageId(),
                envelope.sourceEventType(),
                envelope.requestId(),
                envelope.idempotencyKey(),
                envelope.sourceRxReferenceId(),
                envelope.rawPayloadArchiveId(),
                toOffsetUtc(envelope.receivedAt())
        );
        long resolvedIngestionId = Objects.requireNonNull(ingestionEventId, "Failed to persist ingestion_event");

        if (envelope.pharmacyId() == null) {
            return new CanonicalWriteResult(resolvedIngestionId, null, false);
        }

        ZoneId pharmacyZone = resolvePharmacyZone(schema, envelope.tenantId(), envelope.pharmacyId());
        Instant effectiveEventTimestamp = firstNonNull(
                envelope.datePickedUp(),
                envelope.dateFilled(),
                envelope.dateOrdered(),
                envelope.receivedAt()
        );
        LocalDate businessDate = effectiveEventTimestamp.atZone(pharmacyZone).toLocalDate();

        String insertEventSql = """
                insert into %s.pharmacy_event (
                    tenant_id, pharmacy_id, ingestion_event_id, drug_id,
                    source_system, source_event_type, canonical_event_type,
                    event_timestamp, business_date,
                    prescription_reference_token, fill_reference_token,
                    date_ordered, date_filled, date_picked_up, picked_up_flag,
                    days_supply, auth_refills,
                    quantity_ordered, quantity_dispensed, quantity_remaining,
                    rx_status, bill_type, delivery_method,
                    label_printed_flag, copay_collected_flag, prescriber_npi,
                    total_amount, reversal_flag, enrichment_status, data_quality_status
                )
                values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'not_required', ?)
                on conflict (ingestion_event_id)
                do update set updated_at = %s.pharmacy_event.updated_at
                returning id
                """.formatted(schema, schema);

        Long pharmacyEventId = jdbc.queryForObject(
                insertEventSql,
                Long.class,
                envelope.tenantId(),
                envelope.pharmacyId(),
                resolvedIngestionId,
                drugId,
                envelope.sourceSystem(),
                envelope.sourceEventType(),
                envelope.canonicalEventType(),
                toOffsetUtc(effectiveEventTimestamp),
                businessDate,
                envelope.prescriptionReferenceToken(),
                envelope.fillReferenceToken(),
                toOffsetUtc(envelope.dateOrdered()),
                toOffsetUtc(envelope.dateFilled()),
                toOffsetUtc(envelope.datePickedUp()),
                envelope.pickedUpFlag(),
                envelope.daysSupply(),
                envelope.authRefills(),
                envelope.quantityOrdered(),
                envelope.quantityDispensed(),
                envelope.quantityRemaining(),
                envelope.rxStatus(),
                envelope.billType(),
                envelope.deliveryMethod(),
                envelope.labelPrintedFlag(),
                envelope.copayCollectedFlag(),
                envelope.prescriberNpi(),
                envelope.totalAmount(),
                "claim_reversed".equals(envelope.canonicalEventType()),
                envelope.dataQualityStatus()
        );

        return new CanonicalWriteResult(resolvedIngestionId, pharmacyEventId, false);
    }

    private Long upsertDrugIfPresent(String schema, MinimizedWebhookEnvelope envelope) {
        if (envelope.drugNdc() == null || envelope.drugNdc().isBlank()) {
            return null;
        }
        List<Long> existing = jdbc.queryForList(
                "select id from %s.drug where tenant_id = ? and source_system = ? and ndc = ?".formatted(schema),
                Long.class,
                envelope.tenantId(),
                envelope.sourceSystem(),
                envelope.drugNdc()
        );
        if (!existing.isEmpty()) {
            return existing.getFirst();
        }
        String insertDrugSql = """
                insert into %s.drug (tenant_id, source_system, ndc, drug_name, form, manufacturer_name)
                values (?, ?, ?, ?, ?, ?)
                on conflict (tenant_id, source_system, ndc) where ndc is not null
                do update set last_seen_at = now(), updated_at = now()
                returning id
                """.formatted(schema);
        return jdbc.queryForObject(
                insertDrugSql,
                Long.class,
                envelope.tenantId(),
                envelope.sourceSystem(),
                envelope.drugNdc(),
                envelope.drugName(),
                envelope.drugForm(),
                envelope.manufacturerName()
        );
    }

    private ZoneId resolvePharmacyZone(String schema, long tenantId, long pharmacyId) {
        List<String> zones = jdbc.queryForList(
                "select time_zone from %s.pharmacy where id = ? and tenant_id = ?".formatted(schema),
                String.class,
                pharmacyId,
                tenantId
        );
        if (!zones.isEmpty() && zones.getFirst() != null && !zones.getFirst().isBlank()) {
            try {
                return ZoneId.of(zones.getFirst().strip());
            } catch (Exception ignored) {
            }
        }
        return ZoneOffset.UTC;
    }

    private static OffsetDateTime toOffsetUtc(Instant instant) {
        return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
    }

    @SafeVarargs
    private static <T> T firstNonNull(T... values) {
        for (T value : values) {
            if (value != null) {
                return value;
            }
        }
        throw new IllegalArgumentException("Expected at least one non-null value");
    }
}
