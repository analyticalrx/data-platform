package com.analyticalrx.dataplatform.webhook;

import com.analyticalrx.dataplatform.reconciliation.MinimizedWebhookEnvelope;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;

/**
 * Persists PHI-minimized webhook envelopes idempotently into the V2 app.* canonical tables:
 * app.drug, app.payer, app.ingestion_event, app.pharmacy_event, app.event_payment,
 * and app.prescription_fill.
 * Assumes the caller has set transaction-local RLS context (app.tenant_id).
 */
@Service
public class V2CanonicalWebhookWriter {

    public record PaymentObservation(
            String paymentType,
            String payerSequence,
            String payerName,
            String payerBin,
            String payerPcn,
            BigDecimal billedAmount,
            BigDecimal paidAmount,
            BigDecimal patientResponsibilityAmount,
            BigDecimal copayPaidAmount,
            String paymentStatus
    ) {
    }

    public record CanonicalWriteResult(
            long ingestionEventId,
            Long pharmacyEventId,
            Long prescriptionFillId,
            boolean duplicate
    ) {
    }

    private final JdbcTemplate jdbc;

    public V2CanonicalWebhookWriter(@Qualifier("ingestionJdbcTemplate") JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Convenience overload for webhook events that carry no payment breakdown rows. */
    @Transactional(propagation = Propagation.REQUIRED)
    public CanonicalWriteResult writeCanonicalEvent(MinimizedWebhookEnvelope envelope) {
        return writeCanonicalEvent(envelope, List.of());
    }

    /**
     * Idempotently writes one PHI-minimized webhook event across the V2 canonical tables:
     * {@code app.drug}, {@code app.ingestion_event}, {@code app.pharmacy_event},
     * {@code app.payer}/{@code app.event_payment}, and {@code app.prescription_fill}.
     * Duplicate SQS deliveries short-circuit on {@code (tenant_id, source_system, idempotency_key)}.
     */
    @Transactional(propagation = Propagation.REQUIRED)
    public CanonicalWriteResult writeCanonicalEvent(
            MinimizedWebhookEnvelope envelope,
            List<PaymentObservation> payments
    ) {
        Objects.requireNonNull(envelope, "envelope is required");

        List<Long> existingIngestion = jdbc.queryForList(
                """
                select id from app.ingestion_event
                where tenant_id = ? and source_system = ? and idempotency_key = ?
                """,
                Long.class,
                envelope.tenantId(),
                envelope.sourceSystem(),
                envelope.idempotencyKey()
        );
        if (!existingIngestion.isEmpty()) {
            long ingestionId = existingIngestion.getFirst();
            List<Long> existingEvents = jdbc.queryForList(
                    "select id from app.pharmacy_event where tenant_id = ? and ingestion_event_id = ?",
                    Long.class,
                    envelope.tenantId(),
                    ingestionId
            );
            Long existingEventId = existingEvents.isEmpty() ? null : existingEvents.getFirst();
            return new CanonicalWriteResult(ingestionId, existingEventId, null, true);
        }

        Long drugId = upsertDrugIfPresent(envelope);

        Long ingestionEventId = jdbc.queryForObject(
                """
                insert into app.ingestion_event (
                    tenant_id, pharmacy_id, patient_id, source_system, source_event_id,
                    source_event_type, receiver_request_id, idempotency_key,
                    source_rx_reference_id, raw_payload_archive_id, received_at,
                    processed_at, status, phi_suppression_status
                )
                values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, now(), 'processed', 'suppressed')
                on conflict (tenant_id, source_system, idempotency_key)
                do update set updated_at = app.ingestion_event.updated_at
                returning id
                """,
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
        long resolvedIngestionId = Objects.requireNonNull(
                ingestionEventId, "Failed to persist app.ingestion_event");

        if (envelope.pharmacyId() == null) {
            return new CanonicalWriteResult(resolvedIngestionId, null, null, false);
        }

        ZoneId pharmacyZone = resolvePharmacyZone(envelope.tenantId(), envelope.pharmacyId());
        Instant effectiveEventTimestamp = firstNonNull(
                envelope.datePickedUp(),
                envelope.dateFilled(),
                envelope.dateOrdered(),
                envelope.receivedAt()
        );
        LocalDate businessDate = effectiveEventTimestamp.atZone(pharmacyZone).toLocalDate();
        boolean reversalFlag = "claim_reversed".equals(envelope.canonicalEventType());

        Long pharmacyEventId = jdbc.queryForObject(
                """
                insert into app.pharmacy_event (
                    tenant_id, pharmacy_id, ingestion_event_id, drug_id,
                    source_system, source_event_type, canonical_event_type,
                    event_timestamp, business_date,
                    prescription_reference_token, fill_reference_token,
                    date_ordered, date_filled, date_picked_up, picked_up_flag,
                    days_supply, auth_refills,
                    quantity_ordered, quantity_dispensed, quantity_remaining,
                    rx_status, bill_type, delivery_method,
                    label_printed_flag, copay_collected_flag, prescriber_npi,
                    total_amount, reversal_flag, data_quality_status
                )
                values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                on conflict (tenant_id, ingestion_event_id)
                do update set updated_at = app.pharmacy_event.updated_at
                returning id
                """,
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
                reversalFlag,
                envelope.dataQualityStatus()
        );

        if (pharmacyEventId != null && payments != null && !payments.isEmpty()) {
            persistPayments(envelope, pharmacyEventId, payments);
        }

        Long fillId = null;
        if (envelope.prescriptionReferenceToken() != null && envelope.fillReferenceToken() != null) {
            fillId = upsertPrescriptionFill(envelope, drugId, pharmacyEventId, effectiveEventTimestamp, reversalFlag, payments);
        }

        return new CanonicalWriteResult(resolvedIngestionId, pharmacyEventId, fillId, false);
    }

    /** Persists each insurance or cash payment line into app.event_payment (idempotent per event+sequence). */
    private void persistPayments(
            MinimizedWebhookEnvelope envelope,
            long pharmacyEventId,
            List<PaymentObservation> payments
    ) {
        for (PaymentObservation payment : payments) {
            if (payment == null || payment.paymentType() == null) {
                continue;
            }
            Long payerId = "cash".equals(payment.paymentType())
                    ? null
                    : upsertPayerIfPresent(envelope, payment);

            jdbc.update(
                    """
                    insert into app.event_payment (
                        tenant_id, pharmacy_id, pharmacy_event_id, payer_id,
                        payment_type, payer_sequence, billed_amount, paid_amount,
                        patient_responsibility_amount, copay_paid_amount, payment_status
                    )
                    values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    on conflict (tenant_id, pharmacy_event_id, payment_type, coalesce(payer_sequence, ''))
                    do nothing
                    """,
                    envelope.tenantId(),
                    envelope.pharmacyId(),
                    pharmacyEventId,
                    payerId,
                    payment.paymentType(),
                    payment.payerSequence(),
                    payment.billedAmount(),
                    payment.paidAmount(),
                    payment.patientResponsibilityAmount(),
                    payment.copayPaidAmount(),
                    payment.paymentStatus()
            );
        }
    }

    /** Looks up or inserts a normalized insurance payer row in app.payer keyed by (BIN, PCN, name). */
    private Long upsertPayerIfPresent(MinimizedWebhookEnvelope envelope, PaymentObservation payment) {
        if (payment.payerBin() == null && payment.payerPcn() == null && payment.payerName() == null) {
            return null;
        }
        String binKey = payment.payerBin() == null ? "" : payment.payerBin();
        String pcnKey = payment.payerPcn() == null ? "" : payment.payerPcn();
        String nameKey = payment.payerName() == null ? "" : payment.payerName();

        List<Long> existing = jdbc.queryForList(
                """
                select id from app.payer
                where tenant_id = ? and source_system = ?
                  and coalesce(payer_bin, '') = ?
                  and coalesce(payer_pcn, '') = ?
                  and coalesce(payer_name, '') = ?
                """,
                Long.class,
                envelope.tenantId(),
                envelope.sourceSystem(),
                binKey,
                pcnKey,
                nameKey
        );
        if (!existing.isEmpty()) {
            jdbc.update(
                    "update app.payer set last_seen_at = now(), updated_at = now() where tenant_id = ? and id = ?",
                    envelope.tenantId(),
                    existing.getFirst()
            );
            return existing.getFirst();
        }

        return jdbc.queryForObject(
                """
                insert into app.payer (
                    tenant_id, source_system, payer_type, payer_name, payer_bin, payer_pcn
                )
                values (?, ?, 'insurance', ?, ?, ?)
                returning id
                """,
                Long.class,
                envelope.tenantId(),
                envelope.sourceSystem(),
                payment.payerName(),
                payment.payerBin(),
                payment.payerPcn()
        );
    }

    /**
     * Maintains the latest per-fill snapshot in {@code app.prescription_fill}.
     * Guards state transitions with {@code excluded.last_event_at >= app.prescription_fill.last_event_at}
     * so out-of-order SQS events never regress pickup status, latest event type, or net payment totals,
     * while still allowing a late billing event to backfill missing dollar amounts and allowing a newer
     * {@code claim_billed} event to clear {@code reversed_flag} after a claim reversal/re-bill.
     */
    private Long upsertPrescriptionFill(
            MinimizedWebhookEnvelope envelope,
            Long drugId,
            Long pharmacyEventId,
            Instant effectiveEventTimestamp,
            boolean reversalFlag,
            List<PaymentObservation> payments
    ) {
        boolean pickedUp = Boolean.TRUE.equals(envelope.pickedUpFlag())
                || "fulfillment_picked_up".equals(envelope.canonicalEventType());

        BigDecimal insurancePaid = null;
        BigDecimal patientCopay = null;
        if (payments != null && !payments.isEmpty()) {
            BigDecimal insSum = BigDecimal.ZERO;
            BigDecimal copaySum = BigDecimal.ZERO;
            boolean hasIns = false;
            boolean hasCopay = false;
            for (PaymentObservation p : payments) {
                if ("insurance".equals(p.paymentType()) && p.paidAmount() != null) {
                    insSum = insSum.add(p.paidAmount());
                    hasIns = true;
                }
                BigDecimal copay = p.copayPaidAmount() != null
                        ? p.copayPaidAmount()
                        : p.patientResponsibilityAmount();
                if (copay != null) {
                    copaySum = copaySum.add(copay);
                    hasCopay = true;
                }
            }
            if (hasIns) insurancePaid = insSum;
            if (hasCopay) patientCopay = copaySum;
        }

        return jdbc.queryForObject(
                """
                insert into app.prescription_fill (
                    tenant_id, pharmacy_id, patient_id, drug_id, source_system,
                    prescription_reference_token, fill_reference_token,
                    latest_pharmacy_event_id, latest_canonical_event_type,
                    date_ordered, date_filled, date_picked_up,
                    picked_up_flag, reversed_flag,
                    days_supply, quantity_dispensed,
                    net_total_amount, net_insurance_paid_amount, net_patient_copay_amount,
                    last_event_at
                )
                values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                on conflict (tenant_id, pharmacy_id, fill_reference_token)
                do update set
                    patient_id = coalesce(app.prescription_fill.patient_id, excluded.patient_id),
                    drug_id = coalesce(excluded.drug_id, app.prescription_fill.drug_id),
                    latest_pharmacy_event_id = case
                        when excluded.last_event_at >= coalesce(app.prescription_fill.last_event_at, excluded.last_event_at)
                        then excluded.latest_pharmacy_event_id
                        else app.prescription_fill.latest_pharmacy_event_id
                    end,
                    latest_canonical_event_type = case
                        when excluded.last_event_at >= coalesce(app.prescription_fill.last_event_at, excluded.last_event_at)
                        then excluded.latest_canonical_event_type
                        else app.prescription_fill.latest_canonical_event_type
                    end,
                    date_ordered = coalesce(excluded.date_ordered, app.prescription_fill.date_ordered),
                    date_filled = coalesce(excluded.date_filled, app.prescription_fill.date_filled),
                    date_picked_up = coalesce(excluded.date_picked_up, app.prescription_fill.date_picked_up),
                    picked_up_flag = app.prescription_fill.picked_up_flag or excluded.picked_up_flag,
                    reversed_flag = case
                        when excluded.last_event_at < coalesce(app.prescription_fill.last_event_at, excluded.last_event_at)
                            then app.prescription_fill.reversed_flag
                        when excluded.reversed_flag then true
                        when excluded.latest_canonical_event_type = 'claim_billed' then false
                        else app.prescription_fill.reversed_flag
                    end,
                    days_supply = coalesce(excluded.days_supply, app.prescription_fill.days_supply),
                    quantity_dispensed = coalesce(excluded.quantity_dispensed, app.prescription_fill.quantity_dispensed),
                    net_total_amount = case
                        when excluded.net_total_amount is null then app.prescription_fill.net_total_amount
                        when app.prescription_fill.net_total_amount is null then excluded.net_total_amount
                        when excluded.last_event_at >= coalesce(app.prescription_fill.last_event_at, excluded.last_event_at)
                            then excluded.net_total_amount
                        else app.prescription_fill.net_total_amount
                    end,
                    net_insurance_paid_amount = case
                        when excluded.net_insurance_paid_amount is null then app.prescription_fill.net_insurance_paid_amount
                        when app.prescription_fill.net_insurance_paid_amount is null then excluded.net_insurance_paid_amount
                        when excluded.last_event_at >= coalesce(app.prescription_fill.last_event_at, excluded.last_event_at)
                            then excluded.net_insurance_paid_amount
                        else app.prescription_fill.net_insurance_paid_amount
                    end,
                    net_patient_copay_amount = case
                        when excluded.net_patient_copay_amount is null then app.prescription_fill.net_patient_copay_amount
                        when app.prescription_fill.net_patient_copay_amount is null then excluded.net_patient_copay_amount
                        when excluded.last_event_at >= coalesce(app.prescription_fill.last_event_at, excluded.last_event_at)
                            then excluded.net_patient_copay_amount
                        else app.prescription_fill.net_patient_copay_amount
                    end,
                    last_event_at = greatest(coalesce(app.prescription_fill.last_event_at, excluded.last_event_at), excluded.last_event_at),
                    updated_at = now()
                returning id
                """,
                Long.class,
                envelope.tenantId(),
                envelope.pharmacyId(),
                envelope.internalPatientId(),
                drugId,
                envelope.sourceSystem(),
                envelope.prescriptionReferenceToken(),
                envelope.fillReferenceToken(),
                pharmacyEventId,
                envelope.canonicalEventType(),
                toOffsetUtc(envelope.dateOrdered()),
                toOffsetUtc(envelope.dateFilled()),
                toOffsetUtc(envelope.datePickedUp()),
                pickedUp,
                reversalFlag,
                envelope.daysSupply(),
                envelope.quantityDispensed(),
                envelope.totalAmount(),
                insurancePaid,
                patientCopay,
                toOffsetUtc(effectiveEventTimestamp)
        );
    }

    /** Upserts a drug catalog row in app.drug keyed by normalized 11-digit NDC when present. */
    private Long upsertDrugIfPresent(MinimizedWebhookEnvelope envelope) {
        String normalizedNdc = normalizeElevenDigitNdc(envelope.drugNdc());
        if (normalizedNdc == null && envelope.drugName() == null) {
            return null;
        }
        if (normalizedNdc != null) {
            List<Long> existing = jdbc.queryForList(
                    "select id from app.drug where tenant_id = ? and source_system = ? and ndc = ?",
                    Long.class,
                    envelope.tenantId(),
                    envelope.sourceSystem(),
                    normalizedNdc
            );
            if (!existing.isEmpty()) {
                jdbc.update(
                        """
                        update app.drug
                        set drug_name = coalesce(drug_name, ?),
                            form = coalesce(form, ?),
                            manufacturer_name = coalesce(manufacturer_name, ?),
                            last_seen_at = now(),
                            updated_at = now()
                        where tenant_id = ? and id = ?
                        """,
                        envelope.drugName(),
                        envelope.drugForm(),
                        envelope.manufacturerName(),
                        envelope.tenantId(),
                        existing.getFirst()
                );
                return existing.getFirst();
            }
        }

        return jdbc.queryForObject(
                """
                insert into app.drug (
                    tenant_id, source_system, ndc, drug_name, form, manufacturer_name
                )
                values (?, ?, ?, ?, ?, ?)
                returning id
                """,
                Long.class,
                envelope.tenantId(),
                envelope.sourceSystem(),
                normalizedNdc,
                envelope.drugName(),
                envelope.drugForm(),
                envelope.manufacturerName()
        );
    }

    /** Resolves the pharmacy's configured IANA time zone for computing business_date, defaulting to UTC. */
    private ZoneId resolvePharmacyZone(long tenantId, long pharmacyId) {
        List<String> zones = jdbc.queryForList(
                "select time_zone from app.pharmacy where tenant_id = ? and id = ?",
                String.class,
                tenantId,
                pharmacyId
        );
        if (zones.isEmpty() || zones.getFirst() == null || zones.getFirst().isBlank()) {
            return ZoneOffset.UTC;
        }
        try {
            return ZoneId.of(zones.getFirst().strip());
        } catch (Exception invalidZone) {
            return ZoneOffset.UTC;
        }
    }

    /** Strips non-digit separators from an NDC string and returns it only if it has exactly 11 digits. */
    private static String normalizeElevenDigitNdc(String rawNdc) {
        if (rawNdc == null || rawNdc.isBlank()) {
            return null;
        }
        String digitsOnly = rawNdc.replaceAll("[^0-9]", "");
        return digitsOnly.length() == 11 ? digitsOnly : null;
    }

    /** Returns the first non-null Instant from the candidates, falling back to Instant.now(). */
    private static Instant firstNonNull(Instant... instants) {
        for (Instant instant : instants) {
            if (instant != null) {
                return instant;
            }
        }
        return Instant.now();
    }

    /** Converts an Instant to a UTC OffsetDateTime for PostgreSQL timestamptz parameters. */
    private static OffsetDateTime toOffsetUtc(Instant instant) {
        return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
    }
}
