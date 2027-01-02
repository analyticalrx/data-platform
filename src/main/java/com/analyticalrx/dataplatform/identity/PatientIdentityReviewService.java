package com.analyticalrx.dataplatform.identity;

import com.analyticalrx.dataplatform.auth.model.PlatformUserDetails;
import com.analyticalrx.dataplatform.auth.security.PermissionGuard;
import com.analyticalrx.dataplatform.auth.security.PharmacyAccessGuard;
import com.analyticalrx.dataplatform.config.TenantRlsContext;
import com.analyticalrx.dataplatform.pharmacy.model.PharmacyResponse;
import com.analyticalrx.dataplatform.pharmacy.repository.PharmacyRepository;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Tenant- and pharmacy-scoped operational service for reading and resolving
 * app.patient_identity_review rows under V2 RLS (arx_api_rw role).
 */
@Service
public class PatientIdentityReviewService {

    public static final String REVIEW_READ_PERMISSION = "patient_identity.review.read";
    private static final Set<String> VALID_FILTER_STATUSES = Set.of("OPEN", "RESOLVED", "DISMISSED");
    private static final Set<String> VALID_TARGET_STATUSES = Set.of("RESOLVED", "DISMISSED");

    private final NamedParameterJdbcTemplate jdbc;
    private final TenantRlsContext tenantRls;
    private final PermissionGuard permissionGuard;
    private final PharmacyAccessGuard pharmacyAccessGuard;
    private final PharmacyRepository pharmacyRepository;

    public PatientIdentityReviewService(
            NamedParameterJdbcTemplate jdbc,
            TenantRlsContext tenantRls,
            PermissionGuard permissionGuard,
            PharmacyAccessGuard pharmacyAccessGuard,
            PharmacyRepository pharmacyRepository
    ) {
        this.jdbc = jdbc;
        this.tenantRls = tenantRls;
        this.permissionGuard = permissionGuard;
        this.pharmacyAccessGuard = pharmacyAccessGuard;
        this.pharmacyRepository = pharmacyRepository;
    }

    /**
     * Lists patient identity review items visible to the caller, filtered by optional status
     * (OPEN/RESOLVED/DISMISSED/ALL) and pharmacyKey. Enforces RBAC permission, pharmacy scope,
     * and V2 tenant RLS while never returning raw vendor identifiers or PHI.
     */
    public List<IdentityReviewItem> listReviews(
            PlatformUserDetails user,
            String statusFilter,
            String pharmacyKey,
            int limit
    ) {
        permissionGuard.require(user, REVIEW_READ_PERMISSION);
        String normalizedStatus = normalizeFilterStatus(statusFilter);
        int safeLimit = Math.max(1, Math.min(limit, 200));

        List<PharmacyResponse> accessible = pharmacyRepository.findAccessible(user);
        if (pharmacyKey != null && !pharmacyKey.isBlank()) {
            String trimmedKey = pharmacyKey.strip();
            pharmacyAccessGuard.requirePharmacyAccess(user, trimmedKey);
            accessible = accessible.stream()
                    .filter(p -> p.pharmacyKey().equals(trimmedKey))
                    .toList();
            if (accessible.isEmpty()) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Pharmacy not found");
            }
        }

        List<String> keys = accessible.stream().map(PharmacyResponse::pharmacyKey).toList();
        boolean includeUnscoped = (pharmacyKey == null || pharmacyKey.isBlank())
                && pharmacyAccessGuard.hasTenantWideAccess(user);

        if (keys.isEmpty() && !includeUnscoped) {
            return List.of();
        }

        String schema = tenantRls.canonicalSchema(user.tenantId());
        String pharmacyPredicate = includeUnscoped
                ? "(r.pharmacy_id is null or p.pharmacy_key in (:pharmacyKeys))"
                : "p.pharmacy_key in (:pharmacyKeys)";
        String sql = """
                select r.id,
                       p.pharmacy_key,
                       p.display_name as pharmacy_name,
                       r.source_system,
                       r.issuing_scope,
                       r.source_kind,
                       r.source_reference_key,
                       r.reason_code,
                       r.status,
                       r.candidate_patient_id,
                       r.conflicting_patient_id,
                       r.created_at,
                       r.updated_at
                from %1$s.patient_identity_review r
                left join %1$s.pharmacy p
                  on p.id = r.pharmacy_id and p.tenant_id = r.tenant_id
                where r.tenant_id = :tenantId
                  and (:status is null or r.status = :status)
                  and %2$s
                order by r.created_at desc, r.id desc
                limit :limit
                """.formatted(schema, keys.isEmpty() ? "r.pharmacy_id is null" : pharmacyPredicate);

        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("tenantId", user.tenantId())
                .addValue("status", normalizedStatus)
                .addValue("limit", safeLimit);
        if (!keys.isEmpty()) {
            params.addValue("pharmacyKeys", keys);
        }

        return tenantRls.executeInTenant(user.tenantId(), () ->
                jdbc.query(sql, params, (rs, rowNum) -> new IdentityReviewItem(
                        rs.getLong("id"),
                        rs.getString("pharmacy_key"),
                        rs.getString("pharmacy_name"),
                        rs.getString("source_system"),
                        rs.getString("issuing_scope"),
                        rs.getString("source_kind"),
                        rs.getString("source_reference_key"),
                        rs.getString("reason_code"),
                        rs.getString("status"),
                        rs.getObject("candidate_patient_id", Long.class),
                        rs.getObject("conflicting_patient_id", Long.class),
                        rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                        rs.getObject("updated_at", OffsetDateTime.class).toInstant()
                )));
    }

    /**
     * Marks a single identity review item as RESOLVED or DISMISSED after verifying the caller's
     * permission and pharmacy access scope (tenant-wide access is required for pharmacy-unscoped rows).
     */
    public IdentityReviewItem updateStatus(PlatformUserDetails user, long reviewId, String newStatus) {
        permissionGuard.require(user, REVIEW_READ_PERMISSION);
        String targetStatus = newStatus == null ? "" : newStatus.strip().toUpperCase(Locale.ROOT);
        if (!VALID_TARGET_STATUSES.contains(targetStatus)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Status must be RESOLVED or DISMISSED");
        }

        String schema = tenantRls.canonicalSchema(user.tenantId());
        List<PharmacyResponse> accessible = pharmacyRepository.findAccessible(user);
        Set<String> allowedKeys = accessible.stream()
                .map(PharmacyResponse::pharmacyKey)
                .collect(java.util.stream.Collectors.toSet());
        boolean tenantWide = pharmacyAccessGuard.hasTenantWideAccess(user);

        return tenantRls.executeInTenant(user.tenantId(), () -> {
            String selectSql = """
                    select r.id, p.pharmacy_key
                    from %1$s.patient_identity_review r
                    left join %1$s.pharmacy p on p.id = r.pharmacy_id and p.tenant_id = r.tenant_id
                    where r.tenant_id = :tenantId and r.id = :id
                    """.formatted(schema);
            var lookupParams = new MapSqlParameterSource()
                    .addValue("tenantId", user.tenantId())
                    .addValue("id", reviewId);
            List<String> matchedKeys = jdbc.query(selectSql, lookupParams, (rs, rowNum) -> rs.getString("pharmacy_key"));
            if (matchedKeys.isEmpty()) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Identity review item not found");
            }
            String rowPharmacyKey = matchedKeys.getFirst();
            if (rowPharmacyKey == null && !tenantWide) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Pharmacy scope required for unscoped review");
            }
            if (rowPharmacyKey != null && !allowedKeys.contains(rowPharmacyKey)) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Identity review item not found");
            }

            String updateSql = """
                    update %1$s.patient_identity_review
                    set status = :status, updated_at = now()
                    where tenant_id = :tenantId and id = :id
                    """.formatted(schema);
            jdbc.update(updateSql, new MapSqlParameterSource()
                    .addValue("status", targetStatus)
                    .addValue("tenantId", user.tenantId())
                    .addValue("id", reviewId));

            String fetchSql = """
                    select r.id, p.pharmacy_key, p.display_name as pharmacy_name,
                           r.source_system, r.issuing_scope, r.source_kind, r.source_reference_key,
                           r.reason_code, r.status, r.candidate_patient_id, r.conflicting_patient_id,
                           r.created_at, r.updated_at
                    from %1$s.patient_identity_review r
                    left join %1$s.pharmacy p on p.id = r.pharmacy_id and p.tenant_id = r.tenant_id
                    where r.tenant_id = :tenantId and r.id = :id
                    """.formatted(schema);
            return jdbc.queryForObject(fetchSql, lookupParams, (rs, rowNum) -> new IdentityReviewItem(
                    rs.getLong("id"),
                    rs.getString("pharmacy_key"),
                    rs.getString("pharmacy_name"),
                    rs.getString("source_system"),
                    rs.getString("issuing_scope"),
                    rs.getString("source_kind"),
                    rs.getString("source_reference_key"),
                    rs.getString("reason_code"),
                    rs.getString("status"),
                    rs.getObject("candidate_patient_id", Long.class),
                    rs.getObject("conflicting_patient_id", Long.class),
                    rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                    rs.getObject("updated_at", OffsetDateTime.class).toInstant()
            ));
        });
    }

    /** Validates and normalizes the optional status query parameter, returning null for ALL/blank. */
    private static String normalizeFilterStatus(String statusFilter) {
        if (statusFilter == null || statusFilter.isBlank() || "ALL".equalsIgnoreCase(statusFilter.strip())) {
            return null;
        }
        String upper = statusFilter.strip().toUpperCase(Locale.ROOT);
        if (!VALID_FILTER_STATUSES.contains(upper)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid review status filter");
        }
        return upper;
    }
}
