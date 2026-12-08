package com.analyticalrx.dataplatform.reportupload.dto;

public record ReportUploadResponse(
        long uploadId,
        String status
) {
}