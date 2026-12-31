package com.analyticalrx.dataplatform.reconciliation;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

public record RefillReconciliationView(
        String pharmacyKey,
        Long latestUploadId,
        Instant reportSubmittedAt,
        Instant evaluatedAt,
        List<ReconciledRefillItem> items
) {
    public record ReconciledRefillItem(
            long uploadId,
            long sourceRowNumber,
            Long internalPatientId,
            String verifiedFillReferenceToken,
            String ndc,
            BigDecimal quantity,
            int daysSupply,
            LocalDate dueDate,
            String patientResolutionStatus,
            String fillReconciliationStatus,
            List<String> observedCanonicalEvents,
            boolean pickedUp,
            boolean due
    ) {
    }
}
