package com.analyticalrx.dataplatform.reconciliation;

import com.analyticalrx.dataplatform.auth.access.TenantSchemaResolver;
import com.analyticalrx.dataplatform.auth.model.PlatformUserDetails;
import com.analyticalrx.dataplatform.auth.security.PermissionGuard;
import com.analyticalrx.dataplatform.auth.security.PharmacyAccessGuard;
import com.analyticalrx.dataplatform.config.TenantRlsContext;
import com.analyticalrx.dataplatform.reconciliation.RefillReconciliationView.ReconciledRefillItem;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Array;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.NoSuchElementException;

/**
 * Pharmacy-scoped operational read service for reconciled Refills Due rows and canonical
 * PrimeRx fulfillment observations. Exposes only internal patient IDs and opaque fill tokens,
 * never raw PatientNo, RxNo, RefillNo, or patient demographics.
 */
@Service
public class RefillReconciliationService {

    public static final String REFILL_QUEUE_READ_PERMISSION = "refill_queue.read";

    private record PharmacyContext(long id, String pharmacyKey, String timeZone) {
    }

    private record LatestUpload(long uploadId, Instant createdAt) {
    }

    private final JdbcTemplate jdbc;
    private final TenantRlsContext tenantRls;
    private final PermissionGuard permissionGuard;
    private final PharmacyAccessGuard pharmacyAccessGuard;

    @Autowired
    public RefillReconciliationService(
            JdbcTemplate jdbc,
            TenantRlsContext tenantRls,
            PermissionGuard permissionGuard,
            PharmacyAccessGuard pharmacyAccessGuard
    ) {
        this.jdbc = jdbc;
        this.tenantRls = tenantRls;
        this.permissionGuard = permissionGuard;
        this.pharmacyAccessGuard = pharmacyAccessGuard;
    }

    public RefillReconciliationService(
            JdbcTemplate jdbc,
            TenantSchemaResolver tenantSchemas,
            PermissionGuard permissionGuard,
            PharmacyAccessGuard pharmacyAccessGuard
    ) {
        this(jdbc, TenantRlsContext.legacyOnly(tenantSchemas), permissionGuard, pharmacyAccessGuard);
    }

    public RefillReconciliationView findPharmacyReconciliation(
            PlatformUserDetails user,
            String pharmacyKey,
            Instant asOf
    ) {
        permissionGuard.require(user, REFILL_QUEUE_READ_PERMISSION);
        pharmacyAccessGuard.requirePharmacyAccess(user, pharmacyKey);

        String canonicalSchema = tenantRls.canonicalSchema(user.tenantId());
        String stagingSchema = tenantRls.stagingSchema(user.tenantId());
        Instant effectiveAsOf = asOf != null ? asOf : Instant.now();

        return tenantRls.executeInTenant(user.tenantId(), () -> {
            List<PharmacyContext> pharmacies = jdbc.query(
                    """
                    select id, pharmacy_key, coalesce(time_zone, 'UTC') as time_zone
                    from %s.pharmacy
                    where tenant_id = ? and pharmacy_key = ? and status = 'active'
                    """.formatted(canonicalSchema),
                    (rs, rowNum) -> new PharmacyContext(
                            rs.getLong("id"),
                            rs.getString("pharmacy_key"),
                            rs.getString("time_zone")
                    ),
                    user.tenantId(),
                    pharmacyKey
            );

            if (pharmacies.isEmpty()) {
                throw new NoSuchElementException("Active pharmacy not found in tenant scope");
            }
            PharmacyContext pharmacy = pharmacies.getFirst();

            List<LatestUpload> uploads = jdbc.query(
                    """
                    select upload_id, created_at
                    from control_plane.upload_receipt
                    where tenant_id = ? and pharmacy_key = ?
                      and report_type = 'REFILLS_DUE' and status = 'PROCESSED'
                    order by created_at desc, upload_id desc
                    limit 1
                    """,
                    (rs, rowNum) -> new LatestUpload(
                            rs.getLong("upload_id"),
                            rs.getObject("created_at", OffsetDateTime.class).toInstant()
                    ),
                    user.tenantId(),
                    pharmacy.pharmacyKey()
            );

            if (uploads.isEmpty()) {
                return new RefillReconciliationView(pharmacy.pharmacyKey(), null, null, effectiveAsOf, List.of());
            }

            LatestUpload latestUpload = uploads.getFirst();
            String itemsSql = """
                    select r.upload_id,
                           r.source_row_number,
                           r.patient_id,
                           r.verified_fill_reference_token,
                           r.ndc,
                           r.quantity,
                           r.days_supply,
                           coalesce(r.reported_due_date, (r.refill_due_at at time zone ?)::date) as due_date,
                           r.patient_resolution_status,
                           r.fill_reconciliation_status,
                           coalesce((
                               select array_agg(e.canonical_event_type order by e.event_timestamp nulls last, e.id)
                               from %1$s.pharmacy_event e
                               where e.tenant_id = r.tenant_id
                                 and e.pharmacy_id = ?
                                 and r.verified_fill_reference_token is not null
                                 and e.fill_reference_token = r.verified_fill_reference_token
                                 and lower(e.source_system) = 'primerx'
                           ), array[]::text[]) as observed_events,
                           exists (
                               select 1
                               from %1$s.pharmacy_event e
                               where e.tenant_id = r.tenant_id
                                 and e.pharmacy_id = ?
                                 and r.verified_fill_reference_token is not null
                                 and e.fill_reference_token = r.verified_fill_reference_token
                                 and lower(e.source_system) = 'primerx'
                                 and e.canonical_event_type = 'fulfillment_picked_up'
                                 and e.date_picked_up <= ?
                           ) as picked_up
                    from %2$s.stg_primerx_refills_due r
                    where r.upload_id = ?
                      and r.tenant_id = ?
                      and r.pharmacy_key = ?
                    order by r.source_row_number
                    """.formatted(canonicalSchema, stagingSchema);

            List<ReconciledRefillItem> items = jdbc.query(
                    itemsSql,
                    (rs, rowNum) -> {
                        Array sqlArray = rs.getArray("observed_events");
                        List<String> observedEvents = sqlArray == null
                                ? List.of()
                                : Arrays.asList((String[]) sqlArray.getArray());
                        boolean pickedUp = rs.getBoolean("picked_up");
                        return new ReconciledRefillItem(
                                rs.getLong("upload_id"),
                                rs.getLong("source_row_number"),
                                rs.getObject("patient_id", Long.class),
                                rs.getString("verified_fill_reference_token"),
                                rs.getString("ndc"),
                                rs.getBigDecimal("quantity"),
                                rs.getInt("days_supply"),
                                rs.getObject("due_date", LocalDate.class),
                                rs.getString("patient_resolution_status"),
                                rs.getString("fill_reconciliation_status"),
                                observedEvents,
                                pickedUp,
                                !pickedUp
                        );
                    },
                    pharmacy.timeZone(),
                    pharmacy.id(),
                    pharmacy.id(),
                    effectiveAsOf.atOffset(ZoneOffset.UTC),
                    latestUpload.uploadId(),
                    user.tenantId(),
                    pharmacy.pharmacyKey()
            );

            return new RefillReconciliationView(
                    pharmacy.pharmacyKey(),
                    latestUpload.uploadId(),
                    latestUpload.createdAt(),
                    effectiveAsOf,
                    items
            );
        });
    }
}
