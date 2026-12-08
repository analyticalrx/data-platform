package com.analyticalrx.dataplatform.reportupload.repository;

import java.util.Collection;
import java.util.List;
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

    List<UploadReceipt> findRecent(long tenantId, Collection<String> pharmacyKeys);

    void markFailed(
            long uploadId,
            long tenantId,
            String safeError
    );
}