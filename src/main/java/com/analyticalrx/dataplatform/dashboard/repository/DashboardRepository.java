package com.analyticalrx.dataplatform.dashboard.repository;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import com.analyticalrx.dataplatform.auth.access.TenantSchemaResolver;
import com.analyticalrx.dataplatform.auth.model.PlatformUserDetails;
import com.analyticalrx.dataplatform.config.TenantRlsContext;
import com.analyticalrx.dataplatform.dashboard.model.DashboardResponse.PayerSummary;
import com.analyticalrx.dataplatform.dashboard.model.DashboardResponse.TopDrugSummary;
import com.analyticalrx.dataplatform.dashboard.model.DashboardResponse.TrendPoint;

@Repository
public class DashboardRepository {
    public record StoreActivity(String pharmacyKey, long eventCount, long billedEventCount,
                                long rejectedEventCount, long reversedEventCount,
                                long partialEventCount, LocalDate latestBusinessDate,
                                Instant latestImportedAt) {}

    public record TaskCounts(long openCount, long overdueCount) {}

    public record StoreFillSummary(
            String pharmacyKey,
            long totalRxCount,
            long pickedUpRxCount,
            long notPickedUpRxCount,
            long uniquePatientCount,
            BigDecimal totalRevenue
    ) {}

    public record StorePaymentSummary(
            String pharmacyKey,
            BigDecimal insurancePaidAmount,
            BigDecimal patientCopayAmount
    ) {}

    private final NamedParameterJdbcTemplate jdbc;
    private final TenantRlsContext tenantRls;

    @Autowired
    public DashboardRepository(NamedParameterJdbcTemplate jdbc, TenantRlsContext tenantRls) {
        this.jdbc = jdbc;
        this.tenantRls = tenantRls;
    }

    public DashboardRepository(NamedParameterJdbcTemplate jdbc, TenantSchemaResolver schemaResolver) {
        this(jdbc, TenantRlsContext.legacyOnly(schemaResolver));
    }

    /**
     * Aggregates raw webhook event counts (total, billed, rejected, reversed, partial quality)
     * per pharmacy from {@code app.pharmacy_event} under V2 tenant RLS.
     */
    public Map<String, StoreActivity> activityByStore(PlatformUserDetails user, List<String> pharmacyKeys,
                                                      LocalDate startDate, LocalDate endDate) {
        String schema = tenantRls.canonicalSchema(user.tenantId());
        String sql = """
                select p.pharmacy_key, count(*) as event_count,
                       count(*) filter (where e.canonical_event_type = 'claim_billed') as billed_count,
                       count(*) filter (where e.canonical_event_type = 'claim_rejected') as rejected_count,
                       count(*) filter (where e.canonical_event_type = 'claim_reversed') as reversed_count,
                       count(*) filter (where e.data_quality_status <> 'valid') as partial_count,
                       max(e.business_date) as latest_business_date,
                       max(e.created_at) as latest_imported_at
                from %s.pharmacy_event e
                join %s.pharmacy p on p.id = e.pharmacy_id and p.tenant_id = e.tenant_id
                where e.tenant_id = :tenantId and p.status = 'active'
                  and p.pharmacy_key in (:pharmacyKeys)
                  and e.business_date between :startDate and :endDate
                group by p.pharmacy_key
                """.formatted(schema, schema);
        return tenantRls.executeInTenant(user.tenantId(), () ->
                jdbc.query(sql, params(user, pharmacyKeys, startDate, endDate),
                        (rs, row) -> new StoreActivity(rs.getString("pharmacy_key"), rs.getLong("event_count"),
                                rs.getLong("billed_count"), rs.getLong("rejected_count"),
                                rs.getLong("reversed_count"), rs.getLong("partial_count"),
                                rs.getObject("latest_business_date", LocalDate.class),
                                rs.getObject("latest_imported_at", java.time.OffsetDateTime.class).toInstant()))
                        .stream().collect(Collectors.toMap(StoreActivity::pharmacyKey, Function.identity())));
    }

    /**
     * Aggregates per-pharmacy prescription KPIs (total Rxs, picked-up vs. not-picked-up, unique
     * internal patient count, and non-reversed gross revenue) from {@code app.prescription_fill}.
     */
    public Map<String, StoreFillSummary> fillSummaryByStore(PlatformUserDetails user, List<String> pharmacyKeys,
                                                            LocalDate startDate, LocalDate endDate) {
        if (!tenantRls.isV2Enabled()) {
            return Map.of();
        }
        String sql = """
                select p.pharmacy_key,
                       count(*) as total_rx_count,
                       count(*) filter (where f.picked_up_flag = true) as picked_up_count,
                       count(*) filter (where f.picked_up_flag = false and f.reversed_flag = false) as not_picked_up_count,
                       count(distinct f.patient_id) as unique_patient_count,
                       coalesce(sum(f.net_total_amount) filter (where f.reversed_flag = false), 0) as total_revenue
                from app.prescription_fill f
                join app.pharmacy p on p.id = f.pharmacy_id and p.tenant_id = f.tenant_id
                where f.tenant_id = :tenantId and p.status = 'active'
                  and p.pharmacy_key in (:pharmacyKeys)
                  and coalesce(
                      (f.date_filled at time zone coalesce(p.time_zone, 'UTC'))::date,
                      (f.last_event_at at time zone coalesce(p.time_zone, 'UTC'))::date,
                      (f.created_at at time zone coalesce(p.time_zone, 'UTC'))::date
                  ) between :startDate and :endDate
                group by p.pharmacy_key
                """;
        return tenantRls.executeInTenant(user.tenantId(), () ->
                jdbc.query(sql, params(user, pharmacyKeys, startDate, endDate),
                        (rs, row) -> new StoreFillSummary(
                                rs.getString("pharmacy_key"),
                                rs.getLong("total_rx_count"),
                                rs.getLong("picked_up_count"),
                                rs.getLong("not_picked_up_count"),
                                rs.getLong("unique_patient_count"),
                                rs.getBigDecimal("total_revenue")))
                        .stream().collect(Collectors.toMap(StoreFillSummary::pharmacyKey, Function.identity())));
    }

    /**
     * Aggregates insurance paid and patient copay totals per pharmacy from {@code app.event_payment}
     * joined to {@code app.pharmacy_event} for the requested business-date range.
     */
    public Map<String, StorePaymentSummary> paymentSummaryByStore(PlatformUserDetails user, List<String> pharmacyKeys,
                                                                  LocalDate startDate, LocalDate endDate) {
        if (!tenantRls.isV2Enabled()) {
            return Map.of();
        }
        String sql = """
                select p.pharmacy_key,
                       coalesce(sum(ep.paid_amount) filter (where ep.payment_type = 'insurance'), 0) as insurance_paid,
                       coalesce(sum(coalesce(ep.copay_paid_amount, ep.patient_responsibility_amount, 0)), 0) as patient_copay
                from app.event_payment ep
                join app.pharmacy_event e on e.id = ep.pharmacy_event_id and e.tenant_id = ep.tenant_id
                join app.pharmacy p on p.id = ep.pharmacy_id and p.tenant_id = ep.tenant_id
                where ep.tenant_id = :tenantId and p.status = 'active'
                  and p.pharmacy_key in (:pharmacyKeys)
                  and e.business_date between :startDate and :endDate
                group by p.pharmacy_key
                """;
        return tenantRls.executeInTenant(user.tenantId(), () ->
                jdbc.query(sql, params(user, pharmacyKeys, startDate, endDate),
                        (rs, row) -> new StorePaymentSummary(
                                rs.getString("pharmacy_key"),
                                rs.getBigDecimal("insurance_paid"),
                                rs.getBigDecimal("patient_copay")))
                        .stream().collect(Collectors.toMap(StorePaymentSummary::pharmacyKey, Function.identity())));
    }

    /** Counts OPEN rows in {@code app.patient_identity_review} per pharmacy for operator visibility. */
    public Map<String, Long> openIdentityReviewCountsByStore(PlatformUserDetails user, List<String> pharmacyKeys) {
        if (!tenantRls.isV2Enabled()) {
            return Map.of();
        }
        String sql = """
                select p.pharmacy_key, count(*) as open_reviews
                from app.patient_identity_review r
                join app.pharmacy p on p.id = r.pharmacy_id and p.tenant_id = r.tenant_id
                where r.tenant_id = :tenantId and r.status = 'OPEN'
                  and p.pharmacy_key in (:pharmacyKeys)
                group by p.pharmacy_key
                """;
        var p = new MapSqlParameterSource()
                .addValue("tenantId", user.tenantId())
                .addValue("pharmacyKeys", pharmacyKeys);
        return tenantRls.executeInTenant(user.tenantId(), () ->
                jdbc.query(sql, p, (rs, row) -> Map.entry(rs.getString("pharmacy_key"), rs.getLong("open_reviews")))
                        .stream().collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue)));
    }

    /** Returns the highest-volume drugs (by fill count, then revenue) from {@code app.prescription_fill} + {@code app.drug}. */
    public List<TopDrugSummary> topDrugs(PlatformUserDetails user, List<String> pharmacyKeys,
                                         LocalDate startDate, LocalDate endDate, int limit) {
        if (!tenantRls.isV2Enabled() || pharmacyKeys.isEmpty()) {
            return List.of();
        }
        int safeLimit = Math.max(1, Math.min(limit, 50));
        String sql = """
                select d.ndc,
                       coalesce(d.drug_name, d.generic_name, d.brand_name, 'Unknown Drug') as drug_name,
                       count(*) as fill_count,
                       coalesce(sum(f.quantity_dispensed), 0) as total_quantity,
                       coalesce(sum(f.net_total_amount) filter (where f.reversed_flag = false), 0) as total_revenue
                from app.prescription_fill f
                join app.drug d on d.id = f.drug_id and d.tenant_id = f.tenant_id
                join app.pharmacy p on p.id = f.pharmacy_id and p.tenant_id = f.tenant_id
                where f.tenant_id = :tenantId and p.status = 'active'
                  and p.pharmacy_key in (:pharmacyKeys)
                  and coalesce(
                      (f.date_filled at time zone coalesce(p.time_zone, 'UTC'))::date,
                      (f.last_event_at at time zone coalesce(p.time_zone, 'UTC'))::date,
                      (f.created_at at time zone coalesce(p.time_zone, 'UTC'))::date
                  ) between :startDate and :endDate
                group by d.ndc, coalesce(d.drug_name, d.generic_name, d.brand_name, 'Unknown Drug')
                order by fill_count desc, total_revenue desc, drug_name asc
                limit :limit
                """;
        var p = params(user, pharmacyKeys, startDate, endDate).addValue("limit", safeLimit);
        return tenantRls.executeInTenant(user.tenantId(), () ->
                jdbc.query(sql, p, (rs, row) -> new TopDrugSummary(
                        rs.getString("ndc"),
                        rs.getString("drug_name"),
                        rs.getLong("fill_count"),
                        rs.getBigDecimal("total_quantity"),
                        rs.getBigDecimal("total_revenue"))));
    }

    /** Returns the top insurance payers / payment types ranked by paid amount from {@code app.event_payment} + {@code app.payer}. */
    public List<PayerSummary> topPayers(PlatformUserDetails user, List<String> pharmacyKeys,
                                        LocalDate startDate, LocalDate endDate, int limit) {
        if (!tenantRls.isV2Enabled() || pharmacyKeys.isEmpty()) {
            return List.of();
        }
        int safeLimit = Math.max(1, Math.min(limit, 50));
        String sql = """
                select coalesce(py.payer_name, initcap(ep.payment_type)) as payer_name,
                       py.payer_bin,
                       py.payer_pcn,
                       count(*) as claim_count,
                       coalesce(sum(ep.billed_amount), 0) as billed_amount,
                       coalesce(sum(ep.paid_amount), 0) as paid_amount,
                       coalesce(sum(coalesce(ep.copay_paid_amount, ep.patient_responsibility_amount, 0)), 0) as copay_amount
                from app.event_payment ep
                join app.pharmacy_event e on e.id = ep.pharmacy_event_id and e.tenant_id = ep.tenant_id
                join app.pharmacy p on p.id = ep.pharmacy_id and p.tenant_id = ep.tenant_id
                left join app.payer py on py.id = ep.payer_id and py.tenant_id = ep.tenant_id
                where ep.tenant_id = :tenantId and p.status = 'active'
                  and p.pharmacy_key in (:pharmacyKeys)
                  and e.business_date between :startDate and :endDate
                group by coalesce(py.payer_name, initcap(ep.payment_type)), py.payer_bin, py.payer_pcn
                order by paid_amount desc, claim_count desc, payer_name asc
                limit :limit
                """;
        var p = params(user, pharmacyKeys, startDate, endDate).addValue("limit", safeLimit);
        return tenantRls.executeInTenant(user.tenantId(), () ->
                jdbc.query(sql, p, (rs, row) -> new PayerSummary(
                        rs.getString("payer_name"),
                        rs.getString("payer_bin"),
                        rs.getString("payer_pcn"),
                        rs.getLong("claim_count"),
                        rs.getBigDecimal("billed_amount"),
                        rs.getBigDecimal("paid_amount"),
                        rs.getBigDecimal("copay_amount"))));
    }

    /** Returns daily pharmacy_event volume points ordered chronologically for trend charts. */
    public List<TrendPoint> eventTrend(PlatformUserDetails user, List<String> pharmacyKeys,
                                       LocalDate startDate, LocalDate endDate) {
        String schema = tenantRls.canonicalSchema(user.tenantId());
        String sql = """
                select e.business_date, count(*) as event_count
                from %s.pharmacy_event e
                join %s.pharmacy p on p.id = e.pharmacy_id and p.tenant_id = e.tenant_id
                where e.tenant_id = :tenantId and p.status = 'active'
                  and p.pharmacy_key in (:pharmacyKeys)
                  and e.business_date between :startDate and :endDate
                group by e.business_date order by e.business_date
                """.formatted(schema, schema);
        return tenantRls.executeInTenant(user.tenantId(), () ->
                jdbc.query(sql, params(user, pharmacyKeys, startDate, endDate),
                        (rs, row) -> new TrendPoint(rs.getObject("business_date", LocalDate.class),
                                rs.getLong("event_count"))));
    }

    /** Counts open and overdue operational tasks per pharmacy from the tenant's task table. */
    public Map<String, TaskCounts> taskCountsByStore(PlatformUserDetails user, List<String> pharmacyKeys) {
        String schema = tenantRls.stagingSchema(user.tenantId());
        String sql = """
                select pharmacy_key, count(*) as open_count,
                       count(*) filter (where due_at < now()) as overdue_count
                from %s.task
                where tenant_id = :tenantId and pharmacy_key in (:pharmacyKeys)
                  and status not in ('COMPLETED', 'SKIPPED', 'CANCELED')
                group by pharmacy_key
                """.formatted(schema);
        var params = new MapSqlParameterSource()
                .addValue("tenantId", user.tenantId())
                .addValue("pharmacyKeys", pharmacyKeys);
        return jdbc.query(sql, params, (rs, row) -> Map.entry(rs.getString("pharmacy_key"),
                        new TaskCounts(rs.getLong("open_count"), rs.getLong("overdue_count"))))
                .stream().collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    private MapSqlParameterSource params(PlatformUserDetails user, List<String> pharmacyKeys,
                                         LocalDate startDate, LocalDate endDate) {
        return new MapSqlParameterSource()
                .addValue("tenantId", user.tenantId())
                .addValue("pharmacyKeys", pharmacyKeys)
                .addValue("startDate", startDate)
                .addValue("endDate", endDate);
    }
}
