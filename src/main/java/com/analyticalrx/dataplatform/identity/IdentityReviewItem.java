package com.analyticalrx.dataplatform.identity;

import java.time.Instant;

/**
 * Safe non-PHI projection of app.patient_identity_review for compliance/operations review queues.
 * Never exposes raw PatientNo, RxNo, RefillNo, or patient demographics.
 */
public record IdentityReviewItem(
        long id,
        String pharmacyKey,
        String pharmacyName,
        String sourceSystem,
        String issuingScope,
        String sourceKind,
        String sourceReferenceKey,
        String reasonCode,
        String status,
        Long candidatePatientId,
        Long conflictingPatientId,
        Instant createdAt,
        Instant updatedAt
) {
}
