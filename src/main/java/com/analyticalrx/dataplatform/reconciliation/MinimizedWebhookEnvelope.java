package com.analyticalrx.dataplatform.reconciliation;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * PHI-minimized webhook payload safe for the processed queue and canonical event writer.
 * Direct patient demographics, raw PatientNo, raw RxNo/RefillNo, insurance member IDs,
 * free-text notes, and SIG directions are excluded.
 */
public record MinimizedWebhookEnvelope(
        String idempotencyKey,
        String messageId,
        String requestId,
        long tenantId,
        Long pharmacyId,
        String pharmacyKey,
        String sourceSystem,
        String sourceEventType,
        String canonicalEventType,
        Instant receivedAt,
        long rawPayloadArchiveId,
        Long sourceRxReferenceId,
        Long internalPatientId,
        String prescriptionReferenceToken,
        String fillReferenceToken,
        Instant dateOrdered,
        Instant dateFilled,
        Instant datePickedUp,
        Boolean pickedUpFlag,
        Integer daysSupply,
        Integer authRefills,
        BigDecimal quantityOrdered,
        BigDecimal quantityDispensed,
        BigDecimal quantityRemaining,
        String rxStatus,
        String billType,
        String deliveryMethod,
        Boolean labelPrintedFlag,
        Boolean pharmVerificationDoneFlag,
        Boolean copayCollectedFlag,
        String drugNdc,
        String drugName,
        String drugForm,
        String manufacturerName,
        String prescriberNpi,
        BigDecimal totalAmount,
        String dataQualityStatus
) {
}
