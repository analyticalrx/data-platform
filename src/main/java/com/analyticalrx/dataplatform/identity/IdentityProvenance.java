package com.analyticalrx.dataplatform.identity;

public record IdentityProvenance(
        IdentitySourceKind sourceKind,
        String sourceReferenceKey,
        Long pharmacyId,
        Long rawPayloadArchiveId,
        Long uploadId,
        Long sourceRowNumber
) {
    public static IdentityProvenance forWebhook(String messageReferenceKey, Long pharmacyId, Long rawPayloadArchiveId) {
        return new IdentityProvenance(
                IdentitySourceKind.WEBHOOK,
                messageReferenceKey,
                pharmacyId,
                rawPayloadArchiveId,
                null,
                null
        );
    }

    public static IdentityProvenance forReportRow(long uploadId, long sourceRowNumber, long pharmacyId) {
        return new IdentityProvenance(
                IdentitySourceKind.REPORT_UPLOAD,
                "upload:" + uploadId + ":row:" + sourceRowNumber,
                pharmacyId,
                null,
                uploadId,
                sourceRowNumber
        );
    }
}
