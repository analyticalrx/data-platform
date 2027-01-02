package com.analyticalrx.dataplatform.dashboard.repository;

import com.analyticalrx.dataplatform.auth.access.TenantSchemaResolver;
import com.analyticalrx.dataplatform.auth.model.PlatformUserDetails;
import com.analyticalrx.dataplatform.config.TenantRlsContext;
import com.analyticalrx.dataplatform.dashboard.model.RefillsDueSnapshot;
import com.analyticalrx.dataplatform.dashboard.model.RefillsDueSnapshot.Counts;
import com.analyticalrx.dataplatform.dashboard.model.RefillsDueSnapshot.Status;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

@Repository
public class RefillsDueDashboardRepository {
    private final NamedParameterJdbcTemplate jdbc;
    private final TenantRlsContext tenantRls;

    @Autowired
    public RefillsDueDashboardRepository(NamedParameterJdbcTemplate jdbc, TenantRlsContext tenantRls) {
        this.jdbc = jdbc;
        this.tenantRls = tenantRls;
    }

    public RefillsDueDashboardRepository(NamedParameterJdbcTemplate jdbc, TenantSchemaResolver tenantSchemas) {
        this(jdbc, TenantRlsContext.legacyOnly(tenantSchemas));
    }

    /**
     * Computes today / tomorrow / this-week Refills Due counts per pharmacy in each store's local
     * time zone using the latest PROCESSED {@code REFILLS_DUE} upload in {@code stg_primerx_refills_due}.
     * Any report row whose {@code verified_fill_reference_token} already has a confirmed
     * {@code fulfillment_picked_up} webhook in {@code app.pharmacy_event} is automatically excluded.
     */
    public List<RefillsDueSnapshot> findSnapshots(PlatformUserDetails user, List<String> pharmacyKeys, Instant openedAt) {
        if (pharmacyKeys.isEmpty()) {
            return List.of();
        }
        String canonicalSchema = tenantRls.canonicalSchema(user.tenantId());
        String stagingSchema = tenantRls.stagingSchema(user.tenantId());
        String sql = """
                with pharmacy_dates as (
                    select p.id, p.tenant_id, p.pharmacy_key, p.display_name, zone.name as time_zone,
                           (cast(:openedAt as timestamptz) at time zone zone.name)::date as today
                    from %1$s.pharmacy p
                    left join pg_timezone_names zone on zone.name = p.time_zone
                    where p.tenant_id = :tenantId and p.pharmacy_key in (:pharmacyKeys) and p.status = 'active'
                ), pharmacy_weeks as (
                    select *, today + (7 - extract(isodow from today)::integer) as week_ends_on
                    from pharmacy_dates
                )
                select p.pharmacy_key, p.display_name, p.time_zone, p.today, p.week_ends_on, upload.created_at,
                       totals.due_today, totals.due_tomorrow, totals.due_this_week
                from pharmacy_weeks p
                left join lateral (
                    select upload_id, created_at
                    from control_plane.upload_receipt
                    where tenant_id = p.tenant_id and pharmacy_key = p.pharmacy_key
                      and report_type = 'REFILLS_DUE' and status = 'PROCESSED'
                    order by created_at desc, upload_id desc
                    limit 1
                ) upload on true
                left join lateral (
                    with candidates as (
                        select r.source_row_number, r.verified_fill_reference_token,
                               coalesce(r.reported_due_date, (r.refill_due_at at time zone p.time_zone)::date) as due_on
                        from %2$s.stg_primerx_refills_due r
                        where r.upload_id = upload.upload_id and r.tenant_id = p.tenant_id
                          and r.pharmacy_key = p.pharmacy_key and p.today is not null
                          and not exists (
                              select 1 from %1$s.pharmacy_event e
                              where e.tenant_id = p.tenant_id and e.pharmacy_id = p.id
                                and e.fill_reference_token = r.verified_fill_reference_token
                                and lower(e.source_system) = 'primerx' and e.canonical_event_type = 'fulfillment_picked_up'
                                and e.date_picked_up <= cast(:openedAt as timestamptz)
                          )
                    ), due_dates as (
                        select min(due_on) as due_on
                        from candidates
                        group by verified_fill_reference_token,
                                 case when verified_fill_reference_token is null then source_row_number end
                        having min(due_on) = max(due_on)
                    )
                    select count(*) filter (where due_on = p.today) as due_today,
                           count(*) filter (where due_on = p.today + 1) as due_tomorrow,
                           count(*) filter (where due_on between p.today and p.week_ends_on) as due_this_week
                    from due_dates
                ) totals on upload.upload_id is not null
                order by p.display_name, p.pharmacy_key
                """.formatted(canonicalSchema, stagingSchema);
        var parameters = Map.of("tenantId", user.tenantId(), "pharmacyKeys", pharmacyKeys,
                "openedAt", openedAt.atOffset(ZoneOffset.UTC));
        return tenantRls.executeInTenant(user.tenantId(), () -> jdbc.query(sql, parameters, (row, index) -> {
            LocalDate today = row.getObject("today", LocalDate.class);
            OffsetDateTime submittedAt = row.getObject("created_at", OffsetDateTime.class);
            Status status = Status.AVAILABLE;
            Counts counts = null;
            if (today == null) {
                status = Status.TIME_ZONE_UNAVAILABLE;
            } else if (submittedAt == null) {
                status = Status.NO_REPORT;
            } else {
                counts = new Counts(row.getLong("due_today"), row.getLong("due_tomorrow"), row.getLong("due_this_week"));
            }
            return new RefillsDueSnapshot(row.getString("pharmacy_key"), row.getString("display_name"), status,
                    row.getString("time_zone"), today, row.getObject("week_ends_on", LocalDate.class),
                    submittedAt == null ? null : submittedAt.toInstant(), counts);
        }));
    }
}
