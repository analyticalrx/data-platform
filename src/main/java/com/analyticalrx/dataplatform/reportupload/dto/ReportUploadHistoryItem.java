package com.analyticalrx.dataplatform.reportupload.dto;

import java.time.Instant;

import com.analyticalrx.dataplatform.reportupload.model.UploadStatus;

public record ReportUploadHistoryItem(
        String uploadId,
        String reportType,
        String pharmacyKey,
        String pharmacyName,
        Instant submittedAt,
        UploadStatus status,
        Long committedRowCount,
        String error
) {}
