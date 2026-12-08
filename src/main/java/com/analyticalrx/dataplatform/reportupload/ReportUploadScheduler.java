
package com.analyticalrx.dataplatform.reportupload;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;

import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

final class ReportUploadScheduler {

    private static final Logger log =
            LoggerFactory.getLogger(ReportUploadScheduler.class);

    private final UploadReceiptRepository receipts;
    private final TransactionTemplate transaction;
    private final S3Client s3;
    private final String bucket;
    private final Map<String, ReportUploadWorkflow> workflowsByReportType = new HashMap<>();

    ReportUploadScheduler(UploadReceiptRepository receipts, TransactionTemplate transaction, S3Client s3,
                          String bucket, List<ReportUploadWorkflow> workflows) {
        this.receipts = receipts;
        this.transaction = transaction;
        this.s3 = s3;
        this.bucket = bucket;

        if (workflows.isEmpty()) {
            throw new IllegalStateException("Report upload processing requires at least one workflow");
        }

        for (ReportUploadWorkflow workflow : workflows) {
            String reportType = workflow.reportType();

            if (reportType == null || reportType.isBlank()) {
                throw new IllegalStateException("Report upload workflow must declare a report type");
            }

            if (workflowsByReportType.putIfAbsent(reportType, workflow) != null) {
                throw new IllegalStateException("Multiple report upload workflows registered for " + reportType);
            }
        }
    }

    @Scheduled(fixedDelayString = "${app.report-uploads.poll-delay:5s}", scheduler = "reportUploadTaskScheduler")
    void poll() {
        UploadAttempt attempt = new UploadAttempt();
        Optional<Long> receiptToRetry;

        try {
            receiptToRetry = transaction.execute(status -> processNextReceipt(status, attempt));

        } catch (RuntimeException failure) {

            if (attempt.uploadId == null) {
                log.warn(
                        "Could not poll report upload receipts: reason={}",
                        failure.getClass().getSimpleName());
                return;
            }

            // A database constraint can fail when Spring commits,
            // after the workflow returns.
            log.warn(
                    "Report transaction failed: uploadId={}, reportType={}, reason={}",
                    attempt.uploadId,
                    attempt.reportType,
                    failure.getClass().getSimpleName());

            receiptToRetry = Optional.of(attempt.uploadId);
        }

        if (receiptToRetry.isPresent()) {
            long uploadId = receiptToRetry.get();

            try {
                receipts.deferRetry(uploadId);

                log.warn(
                        "Report processing retry deferred: uploadId={}, reportType={}",
                        uploadId,
                        attempt.reportType);

            } catch (RuntimeException failure) {

                log.warn(
                        "Could not defer report retry: uploadId={}, reportType={}, reason={}",
                        uploadId,
                        attempt.reportType,
                        failure.getClass().getSimpleName());
            }
        }
    }

    private Optional<Long> processNextReceipt(
            TransactionStatus status,
            UploadAttempt attempt) {

        Optional<UploadReceipt> next = receipts.lockNextSavedReceipt();

        if (next.isEmpty()) {
            return Optional.empty();
        }

        UploadReceipt receipt = next.get();

        attempt.uploadId = receipt.uploadId();
        attempt.reportType = receipt.reportType();

        ReportUploadWorkflow workflow =
                workflowsByReportType.get(receipt.reportType());

        if (workflow == null) {

            log.warn(
                    "Report processing will retry: uploadId={}, reportType={}, reason=NO_WORKFLOW_REGISTERED",
                    receipt.uploadId(),
                    receipt.reportType());

            return Optional.of(receipt.uploadId());
        }

        try {
            processReceipt(receipt, workflow);
            return Optional.empty();

        } catch (IOException | RuntimeException failure) {

            status.setRollbackOnly();

            log.warn(
                    "Report processing will retry: uploadId={}, reportType={}, reason={}",
                    receipt.uploadId(),
                    receipt.reportType(),
                    failure.getClass().getSimpleName());

            return Optional.of(receipt.uploadId());
        }
    }

    private void processReceipt(
            UploadReceipt receipt,
            ReportUploadWorkflow workflow) throws IOException {

        GetObjectRequest request = GetObjectRequest.builder()
                .bucket(bucket)
                .key(receipt.objectKey())
                .build();

        // Log the start of report processing.
        log.info(
                "Report processing started: uploadId={}, reportType={}",
                receipt.uploadId(),
                receipt.reportType());

        ReportUploadResult result;

        try (InputStream report = s3.getObject(request)) {
            result = workflow.process(receipt, report);
        }

        switch (result) {
            case ReportUploadResult.Processed processed ->
                    receipts.markProcessed(
                            receipt.uploadId(),
                            processed.rowCount());

            case ReportUploadResult.Rejected rejected ->
                    receipts.markFailed(
                            receipt.uploadId(),
                            rejected.errorCode());
        }

        // Log the final processing outcome only after
        // the database transaction commits successfully.
        TransactionSynchronizationManager.registerSynchronization(
                new TransactionSynchronization() {

                    @Override
                    public void afterCommit() {

                        switch (result) {

                            case ReportUploadResult.Processed processed ->
                                    log.info(
                                            "Report processing completed: uploadId={}, reportType={}, committedRowCount={}",
                                            receipt.uploadId(),
                                            receipt.reportType(),
                                            processed.rowCount());

                            case ReportUploadResult.Rejected rejected ->
                                    log.warn(
                                            "Report processing failed: uploadId={}, reportType={}, reason={}",
                                            receipt.uploadId(),
                                            receipt.reportType(),
                                            rejected.errorCode());
                        }
                    }
                });
    }

    private static final class UploadAttempt {
        private Long uploadId;
        private String reportType;
    }
}
