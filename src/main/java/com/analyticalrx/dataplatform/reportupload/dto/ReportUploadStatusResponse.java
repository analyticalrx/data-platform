package com.analyticalrx.dataplatform.reportupload.dto;

import com.analyticalrx.dataplatform.reportupload.model.UploadStatus;

public record ReportUploadStatusResponse(
        long uploadId,
        UploadStatus status,
        Long committedRowCount,
        String error
) {
}