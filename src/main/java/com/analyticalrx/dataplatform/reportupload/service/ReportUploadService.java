
package com.analyticalrx.dataplatform.reportupload.service;

import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import com.analyticalrx.dataplatform.auth.model.PlatformUserDetails;
import com.analyticalrx.dataplatform.pharmacy.model.PharmacyResponse;
import com.analyticalrx.dataplatform.pharmacy.repository.PharmacyRepository;
import com.analyticalrx.dataplatform.reportupload.dto.ReportUploadHistoryItem;
import com.analyticalrx.dataplatform.reportupload.dto.ReportUploadResponse;
import com.analyticalrx.dataplatform.reportupload.dto.ReportUploadStatusResponse;
import com.analyticalrx.dataplatform.reportupload.model.UploadReceipt;
import com.analyticalrx.dataplatform.reportupload.model.UploadStatus;
import com.analyticalrx.dataplatform.reportupload.repository.UploadReceiptRepository;
import com.analyticalrx.dataplatform.reportupload.storage.ReportObjectStorage;
import com.analyticalrx.dataplatform.reportupload.validation.FileValidator;

@Service
public class ReportUploadService {

    private static final Logger log =
            LoggerFactory.getLogger(ReportUploadService.class);

    // Approved maximum upload size: 100 MB.
    private static final long MAX_FILE_SIZE = 100L * 1024 * 1024;

    // UTC timestamp format for S3 object keys.
    private static final DateTimeFormatter OBJECT_KEY_TIMESTAMP =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmssSSS'Z'")
                    .withZone(ZoneOffset.UTC);

    private final PharmacyRepository pharmacyRepository;
    private final FileValidator fileValidator;
    private final UploadReceiptRepository uploadReceiptRepository;
    private final ReportObjectStorage reportObjectStorage;
    private final EnabledReportService enabledReportService;

    public ReportUploadService(
            PharmacyRepository pharmacyRepository,
            FileValidator fileValidator,
            UploadReceiptRepository uploadReceiptRepository,
            ReportObjectStorage reportObjectStorage,
            EnabledReportService enabledReportService) {

        this.pharmacyRepository = pharmacyRepository;
        this.fileValidator = fileValidator;
        this.uploadReceiptRepository = uploadReceiptRepository;
        this.reportObjectStorage = reportObjectStorage;
        this.enabledReportService = enabledReportService;
    }

    // Validate authentication, pharmacy access, report type and file.
    public void validateUpload(
            PlatformUserDetails user,
            String pharmacyKey,
            String reportType,
            MultipartFile file) {

        if (user == null) {
            throw new ResponseStatusException(
                    HttpStatus.UNAUTHORIZED,
                    "Authentication required");
        }

        if (pharmacyKey == null || pharmacyKey.isBlank()) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Pharmacy key is required");
        }

        if (reportType == null || reportType.isBlank()) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Report type is required");
        }

        // Verify pharmacy access and tenant ownership.
        if (pharmacyRepository.findActiveByKey(
                user, pharmacyKey).isEmpty()) {

            throw new ResponseStatusException(
                    HttpStatus.NOT_FOUND,
                    "Pharmacy not found");
        }

        // Reject unsupported or disabled report types.
        if (!enabledReportService.isEnabled(reportType)) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Report type is not enabled");
        }

        // Validate the uploaded file.
        try {
            fileValidator.validate(file, MAX_FILE_SIZE);

        } catch (IllegalArgumentException ex) {

            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    ex.getMessage());
        }
    }

    public List<ReportUploadHistoryItem> listRecentUploads(PlatformUserDetails user) {
        if (user == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Authentication required");
        }

        var pharmacies = pharmacyRepository.findAccessible(user).stream()
                .collect(Collectors.toMap(PharmacyResponse::pharmacyKey, PharmacyResponse::displayName));

        return uploadReceiptRepository.findRecent(user.tenantId(), pharmacies.keySet()).stream()
                .map(receipt -> new ReportUploadHistoryItem(
                        Long.toString(receipt.uploadId()),
                        receipt.reportType(),
                        receipt.pharmacyKey(),
                        pharmacies.get(receipt.pharmacyKey()),
                        receipt.createdAt(),
                        receipt.status(),
                        committedRows(receipt),
                        safeError(receipt)))
                .toList();
    }

    // Retrieve the status of an authorized upload.
    public ReportUploadStatusResponse getUploadStatus(
            PlatformUserDetails user,
            long uploadId) {

        if (user == null) {
            throw new ResponseStatusException(
                    HttpStatus.UNAUTHORIZED,
                    "Authentication required");
        }

        UploadReceipt receipt = uploadReceiptRepository
                .findByUploadId(uploadId, user.tenantId())
                .orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.NOT_FOUND,
                        "Upload not found"));

        // Verify access to the receipt's pharmacy.
        if (pharmacyRepository.findActiveByKey(
                user, receipt.pharmacyKey()).isEmpty()) {

            throw new ResponseStatusException(
                    HttpStatus.NOT_FOUND,
                    "Upload not found");
        }

        return new ReportUploadStatusResponse(
                receipt.uploadId(),
                receipt.status(),
                committedRows(receipt),
                safeError(receipt));
    }

    private static Long committedRows(UploadReceipt receipt) {
        return receipt.status() == UploadStatus.PROCESSED ? receipt.committedRowCount() : null;
    }

    private static String safeError(UploadReceipt receipt) {
        return receipt.status() == UploadStatus.FAILED ? receipt.safeError() : null;
    }

    // Accept and store an authorized report upload.
    public ReportUploadResponse uploadReport(
            PlatformUserDetails user,
            String pharmacyKey,
            String reportType,
            MultipartFile file) {

        // Step 1: Validate the request.
        validateUpload(user, pharmacyKey, reportType, file);

        // Step 2: Generate a unique S3 object key containing
        // the report type, UTC timestamp and UUID.
        String timestamp =
                OBJECT_KEY_TIMESTAMP.format(Instant.now());

        String safeReportType =
                reportType.replaceAll("[^a-zA-Z0-9_-]", "_");

        String objectKey = "incoming/"
                + safeReportType + "/"
                + timestamp + "_"
                + UUID.randomUUID();

        // Step 3: Upload the file to S3.
        try (InputStream content = file.getInputStream()) {

            String contentType = file.getContentType();

            if (contentType == null || contentType.isBlank()) {
                contentType = "application/octet-stream";
            }

            reportObjectStorage.upload(
                    objectKey,
                    content,
                    file.getSize(),
                    contentType
            );

        } catch (IOException | RuntimeException ex) {

            log.warn(
                    "Report storage failed for object key: {} ({})",
                    objectKey,
                    ex.getClass().getSimpleName());

            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "Unable to store uploaded file");
        }

        // Step 4: Insert a SAVED receipt after S3 acceptance.
        UploadReceipt receipt;

        try {
            receipt = uploadReceiptRepository.reserve(
                    user.tenantId(),
                    pharmacyKey,
                    reportType,
                    objectKey
            );

        } catch (RuntimeException ex) {

            log.error(
                    "Unable to create receipt for stored object: {} ({})",
                    objectKey,
                    ex.getClass().getSimpleName());

            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "Unable to register uploaded file");
        }

        // Step 5: Return the PostgreSQL-generated upload ID.
        return new ReportUploadResponse(
                receipt.uploadId(),
                receipt.status().name()
        );
    }
}
