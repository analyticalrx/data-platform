package com.analyticalrx.dataplatform.identity;

public sealed interface PatientResolutionResult
        permits PatientResolutionResult.Resolved, PatientResolutionResult.NeedsReview {

    enum ResolutionOutcome {
        CREATED,
        MATCHED,
        KEY_ROTATED_MATCH
    }

    record Resolved(
            long patientId,
            long patientSourceReferenceId,
            ResolutionOutcome outcome
    ) implements PatientResolutionResult {
    }

    record NeedsReview(
            long reviewId,
            IdentityReviewReason reason
    ) implements PatientResolutionResult {
    }
}
