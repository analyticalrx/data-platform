package com.analyticalrx.dataplatform.reportupload.repository;

import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import com.analyticalrx.dataplatform.reportupload.model.UploadReceipt;
import com.analyticalrx.dataplatform.reportupload.model.UploadStatus;

@Repository
public class JdbcUploadReceiptRepository
        implements UploadReceiptRepository {

    private final JdbcTemplate jdbcTemplate;
    private final NamedParameterJdbcTemplate namedJdbcTemplate;

    public JdbcUploadReceiptRepository(NamedParameterJdbcTemplate namedJdbcTemplate) {
        this.namedJdbcTemplate = namedJdbcTemplate;
        this.jdbcTemplate = namedJdbcTemplate.getJdbcTemplate();
    }

    private static final RowMapper<UploadReceipt> RECEIPT_MAPPER =
            (rs, rowNum) -> new UploadReceipt(
                    rs.getLong("upload_id"),
                    rs.getLong("tenant_id"),
                    rs.getString("pharmacy_key"),
                    rs.getString("report_type"),
                    UploadStatus.valueOf(rs.getString("status")),
                    rs.getObject("committed_row_count", Long.class),
                    rs.getString("safe_error"),
                    rs.getObject("created_at", OffsetDateTime.class).toInstant()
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
                          committed_row_count, safe_error, created_at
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
                       committed_row_count, safe_error, created_at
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
    public List<UploadReceipt> findRecent(long tenantId, Collection<String> pharmacyKeys) {
        if (pharmacyKeys.isEmpty()) {
            return List.of();
        }

        String sql = """
                SELECT upload_id, tenant_id, pharmacy_key, report_type, status,
                       committed_row_count, safe_error, created_at
                FROM control_plane.upload_receipt
                WHERE tenant_id = :tenantId
                  AND pharmacy_key IN (:pharmacyKeys)
                ORDER BY created_at DESC, upload_id DESC
                LIMIT 100
                """;
        return namedJdbcTemplate.query(sql, Map.of(
                "tenantId", tenantId, "pharmacyKeys", pharmacyKeys), RECEIPT_MAPPER);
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