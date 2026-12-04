package com.analyticalrx.dataplatform.reportupload.repository;

import java.util.Optional;

import com.analyticalrx.dataplatform.reportupload.model.UploadReceipt;

public interface UploadReceiptRepository {

    UploadReceipt reserve(
            long tenantId,
            String pharmacyKey,
            String reportType,
            String objectKey
    );

    Optional<UploadReceipt> findByUploadId(
            long uploadId,
            long tenantId
    );

    void markFailed(
            long uploadId,
            long tenantId,
            String safeError
    );
}