package com.analyticalrx.dataplatform.reportupload.model;

import java.time.Instant;

public record UploadReceipt(
        long uploadId,
        long tenantId,
        String pharmacyKey,
        String reportType,
        UploadStatus status,
        Long committedRowCount,
        String safeError,
        Instant createdAt
) {
}