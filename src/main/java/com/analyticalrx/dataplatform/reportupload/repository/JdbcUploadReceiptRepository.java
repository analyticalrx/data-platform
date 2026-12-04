package com.analyticalrx.dataplatform.reportupload.repository;

import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import com.analyticalrx.dataplatform.reportupload.model.UploadReceipt;
import com.analyticalrx.dataplatform.reportupload.model.UploadStatus;

@Repository
public class JdbcUploadReceiptRepository
        implements UploadReceiptRepository {

    private final JdbcTemplate jdbcTemplate;

    public JdbcUploadReceiptRepository(
            JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    private static final RowMapper<UploadReceipt> RECEIPT_MAPPER =
            (rs, rowNum) -> new UploadReceipt(
                    rs.getLong("upload_id"),
                    rs.getLong("tenant_id"),
                    rs.getString("pharmacy_key"),
                    rs.getString("report_type"),
                    UploadStatus.valueOf(rs.getString("status")),
                    rs.getObject("committed_row_count", Long.class),
                    rs.getString("safe_error")
            );
@Override
public UploadReceipt reserve(
        long tenantId,
        String pharmacyKey,
        String reportType,
        String objectKey) {

    String sql = """
            INSERT INTO control_plane.upload_receipt (
                tenant_id,
                pharmacy_key,
                report_type,
                object_key,
                status
            )
            VALUES (?, ?, ?, ?, 'SAVED')
            RETURNING upload_id, tenant_id, pharmacy_key,
                      report_type, status,
                      committed_row_count, safe_error
            """;

    return jdbcTemplate.queryForObject(
            sql,
            RECEIPT_MAPPER,
            tenantId,
            pharmacyKey,
            reportType,
            objectKey
    );
}
    @Override
    public Optional<UploadReceipt> findByUploadId(
            long uploadId,
            long tenantId) {

        String sql = """
                SELECT upload_id, tenant_id, pharmacy_key,
                       report_type, status,
                       committed_row_count, safe_error
                FROM control_plane.upload_receipt
                WHERE upload_id = ?
                  AND tenant_id = ?
                """;

        return jdbcTemplate.query(
                sql,
                RECEIPT_MAPPER,
                uploadId,
                tenantId
        ).stream().findFirst();
    }

    @Override
    public void markFailed(
            long uploadId,
            long tenantId,
            String safeError) {

        String sql = """
                UPDATE control_plane.upload_receipt
                SET status = 'FAILED',
                    safe_error = ?,
                    updated_at = NOW()
                WHERE upload_id = ?
                  AND tenant_id = ?
                  AND status = 'QUEUED'
                """;

        jdbcTemplate.update(
                sql,
                safeError,
                uploadId,
                tenantId
        );
    }
}