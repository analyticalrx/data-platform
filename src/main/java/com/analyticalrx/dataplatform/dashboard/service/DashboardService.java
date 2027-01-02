package com.analyticalrx.dataplatform.dashboard.service;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import com.analyticalrx.dataplatform.auth.model.PlatformUserDetails;
import com.analyticalrx.dataplatform.auth.security.PermissionGuard;
import com.analyticalrx.dataplatform.dashboard.model.DashboardResponse;
import com.analyticalrx.dataplatform.dashboard.model.DashboardResponse.PayerSummary;
import com.analyticalrx.dataplatform.dashboard.model.DashboardResponse.TopDrugSummary;
import com.analyticalrx.dataplatform.dashboard.model.RefillsDueSnapshot;
import com.analyticalrx.dataplatform.dashboard.repository.DashboardRepository;
import com.analyticalrx.dataplatform.dashboard.repository.DashboardRepository.StoreActivity;
import com.analyticalrx.dataplatform.dashboard.repository.DashboardRepository.StoreFillSummary;
import com.analyticalrx.dataplatform.dashboard.repository.DashboardRepository.StorePaymentSummary;
import com.analyticalrx.dataplatform.dashboard.repository.DashboardRepository.TaskCounts;
import com.analyticalrx.dataplatform.dashboard.repository.RefillsDueDashboardRepository;
import com.analyticalrx.dataplatform.pharmacy.model.PharmacyResponse;
import com.analyticalrx.dataplatform.pharmacy.repository.PharmacyRepository;

@Service
public class DashboardService {
    private static final Logger log = LoggerFactory.getLogger(DashboardService.class);
    private static final Set<String> PHARMACIST_PERMISSIONS = Set.of(
            "dashboard.pharmacist.read", "dashboard.technician.read");
    private static final Set<String> FINANCE_PERMISSIONS = Set.of(
            "dashboard.bookkeeper.read", "dashboard.owner.read");
    private static final Set<String> TOP_DRUGS_PERMISSIONS = Set.of(
            "dashboard.owner.read", "dashboard.store_manager.read",
            "dashboard.pharmacist.read", "dashboard.technician.read");

    private final DashboardRepository dashboardRepository;
    private final PharmacyRepository pharmacyRepository;
    private final PermissionGuard permissionGuard;
    private final RefillsDueDashboardRepository refillsDueRepository;

    @Autowired
    public DashboardService(DashboardRepository dashboardRepository, PharmacyRepository pharmacyRepository,
                            PermissionGuard permissionGuard, RefillsDueDashboardRepository refillsDueRepository) {
        this.dashboardRepository = dashboardRepository;
        this.pharmacyRepository = pharmacyRepository;
        this.permissionGuard = permissionGuard;
        this.refillsDueRepository = refillsDueRepository;
    }

    public DashboardService(DashboardRepository dashboardRepository, PharmacyRepository pharmacyRepository,
                            PermissionGuard permissionGuard) {
        this(dashboardRepository, pharmacyRepository, permissionGuard, null);
    }

    /**
     * Builds the Owner dashboard (all accessible pharmacies, includes both Top Drugs and Top Payers).
     * Requires {@code dashboard.owner.read}.
     */
    @Transactional(readOnly = true)
    public DashboardResponse owner(PlatformUserDetails user, LocalDate startDate, LocalDate endDate,
                                   String pharmacyKey) {
        permissionGuard.require(user, "dashboard.owner.read");
        return build("owner", user, startDate, endDate, pharmacyKey, true, true);
    }

    /**
     * Builds the Store Manager operational dashboard (includes Top Drugs, excludes Payer breakdown).
     * Requires {@code dashboard.store_manager.read}.
     */
    @Transactional(readOnly = true)
    public DashboardResponse storeManager(PlatformUserDetails user, LocalDate startDate, LocalDate endDate,
                                          String pharmacyKey) {
        permissionGuard.require(user, "dashboard.store_manager.read");
        return build("store-manager", user, startDate, endDate, pharmacyKey, true, false);
    }

    /**
     * Builds the Pharmacist / Technician workflow dashboard (fills, pickup status, refills due, Top Drugs).
     * Requires {@code dashboard.pharmacist.read} or {@code dashboard.technician.read}.
     */
    @Transactional(readOnly = true)
    public DashboardResponse pharmacist(PlatformUserDetails user, LocalDate startDate, LocalDate endDate,
                                        String pharmacyKey) {
        requireAnyPermission(user, PHARMACIST_PERMISSIONS, "Pharmacist dashboard access denied");
        return build("pharmacist", user, startDate, endDate, pharmacyKey, true, false);
    }

    /**
     * Builds the Finance / Bookkeeper revenue dashboard (gross revenue, insurance paid, copay, Top Payers).
     * Requires {@code dashboard.bookkeeper.read} or {@code dashboard.owner.read}.
     */
    @Transactional(readOnly = true)
    public DashboardResponse finance(PlatformUserDetails user, LocalDate startDate, LocalDate endDate,
                                     String pharmacyKey) {
        requireAnyPermission(user, FINANCE_PERMISSIONS, "Finance dashboard access denied");
        return build("finance", user, startDate, endDate, pharmacyKey, false, true);
    }

    /** Returns the top dispensed drugs (by fill count and revenue) across the caller's scoped pharmacies. */
    @Transactional(readOnly = true)
    public List<TopDrugSummary> topDrugs(PlatformUserDetails user, LocalDate startDate, LocalDate endDate,
                                         String pharmacyKey, int limit) {
        requireAnyPermission(user, TOP_DRUGS_PERMISSIONS, "Top drugs dashboard access denied");
        LocalDate end = endDate == null ? LocalDate.now(ZoneOffset.UTC) : endDate;
        LocalDate start = startDate == null ? end.minusDays(29) : startDate;
        validateDateRange(start, end);
        List<PharmacyResponse> pharmacies = resolveScopedPharmacies(user, pharmacyKey);
        List<String> keys = pharmacies.stream().map(PharmacyResponse::pharmacyKey).toList();
        return dashboardRepository.topDrugs(user, keys, start, end, limit);
    }

    /**
     * Assembles a role-scoped {@link DashboardResponse} by combining per-store event activity,
     * prescription fill totals, payer/payment totals, open tasks, identity review counts, and
     * Refills Due counts. Defaults to a 30-day window ending today (UTC) when dates are omitted.
     */
    private DashboardResponse build(String dashboardId, PlatformUserDetails user, LocalDate startDate,
                                    LocalDate endDate, String pharmacyKey,
                                    boolean includeTopDrugs, boolean includeTopPayers) {
        LocalDate end = endDate == null ? LocalDate.now(ZoneOffset.UTC) : endDate;
        LocalDate start = startDate == null ? end.minusDays(29) : startDate;
        validateDateRange(start, end);

        List<PharmacyResponse> pharmacies = resolveScopedPharmacies(user, pharmacyKey);
        List<String> keys = pharmacies.stream().map(PharmacyResponse::pharmacyKey).toList();
        Instant now = Instant.now();

        Map<String, StoreActivity> activity = keys.isEmpty() ? Map.of()
                : nonNullMap(dashboardRepository.activityByStore(user, keys, start, end));
        Map<String, TaskCounts> tasks = keys.isEmpty() ? Map.of()
                : nonNullMap(dashboardRepository.taskCountsByStore(user, keys));
        Map<String, StoreFillSummary> fills = keys.isEmpty() ? Map.of()
                : nonNullMap(dashboardRepository.fillSummaryByStore(user, keys, start, end));
        Map<String, StorePaymentSummary> payments = keys.isEmpty() ? Map.of()
                : nonNullMap(dashboardRepository.paymentSummaryByStore(user, keys, start, end));
        Map<String, Long> identityReviews = keys.isEmpty() ? Map.of()
                : nonNullMap(dashboardRepository.openIdentityReviewCountsByStore(user, keys));
        Map<String, RefillsDueSnapshot> refillsByStore = loadRefillsSafely(user, keys, now);

        List<DashboardResponse.TrendPoint> trend = keys.isEmpty() ? List.of()
                : nonNullList(dashboardRepository.eventTrend(user, keys, start, end));
        List<TopDrugSummary> topDrugs = (keys.isEmpty() || !includeTopDrugs) ? List.of()
                : nonNullList(dashboardRepository.topDrugs(user, keys, start, end, 10));
        List<PayerSummary> topPayers = (keys.isEmpty() || !includeTopPayers) ? List.of()
                : nonNullList(dashboardRepository.topPayers(user, keys, start, end, 10));

        long eventCount = 0, billedCount = 0, rejectedCount = 0, reversedCount = 0;
        long openTasks = 0, overdueTasks = 0, openReviews = 0;
        long totalRxs = 0, pickedUpRxs = 0, notPickedUpRxs = 0, uniquePatients = 0;
        BigDecimal totalRevenue = BigDecimal.ZERO;
        BigDecimal totalInsPaid = BigDecimal.ZERO;
        BigDecimal totalPatCopay = BigDecimal.ZERO;
        long dueToday = 0, dueTomorrow = 0, dueThisWeek = 0;
        boolean hasRefills = false;
        boolean hasFills = false;
        boolean hasPayments = false;
        boolean partial = false;
        LocalDate latestBusinessDate = null;
        Instant latestImportedAt = null;
        List<DashboardResponse.Store> stores = new ArrayList<>();

        for (PharmacyResponse pharmacy : pharmacies) {
            String key = pharmacy.pharmacyKey();
            StoreActivity a = activity.get(key);
            TaskCounts t = tasks.getOrDefault(key, new TaskCounts(0, 0));
            StoreFillSummary f = fills.get(key);
            StorePaymentSummary pay = payments.get(key);
            long storeReviews = identityReviews.getOrDefault(key, 0L);
            RefillsDueSnapshot r = refillsByStore.get(key);
            RefillsDueSnapshot.Counts rCounts = (r != null && r.status() == RefillsDueSnapshot.Status.AVAILABLE)
                    ? r.counts() : null;

            openTasks += t.openCount();
            overdueTasks += t.overdueCount();
            openReviews += storeReviews;

            if (f != null) {
                hasFills = true;
                totalRxs += f.totalRxCount();
                pickedUpRxs += f.pickedUpRxCount();
                notPickedUpRxs += f.notPickedUpRxCount();
                uniquePatients += f.uniquePatientCount();
                totalRevenue = totalRevenue.add(f.totalRevenue());
            }
            if (pay != null) {
                hasPayments = true;
                totalInsPaid = totalInsPaid.add(pay.insurancePaidAmount());
                totalPatCopay = totalPatCopay.add(pay.patientCopayAmount());
            }
            if (rCounts != null) {
                hasRefills = true;
                dueToday += rCounts.today();
                dueTomorrow += rCounts.tomorrow();
                dueThisWeek += rCounts.thisWeek();
            }

            String status = "NO_DATA";
            if (a != null) {
                eventCount += a.eventCount();
                billedCount += a.billedEventCount();
                rejectedCount += a.rejectedEventCount();
                reversedCount += a.reversedEventCount();
                partial |= a.partialEventCount() > 0;
                status = a.partialEventCount() > 0 ? "PARTIAL" : "AVAILABLE";
                if (latestBusinessDate == null || a.latestBusinessDate().isAfter(latestBusinessDate)) {
                    latestBusinessDate = a.latestBusinessDate();
                }
                if (latestImportedAt == null || a.latestImportedAt().isAfter(latestImportedAt)) {
                    latestImportedAt = a.latestImportedAt();
                }
            }

            DashboardResponse.Metrics storeMetrics = new DashboardResponse.Metrics(
                    a == null ? null : a.eventCount(),
                    a == null ? null : a.billedEventCount(),
                    a == null ? null : a.rejectedEventCount(),
                    a == null ? null : a.reversedEventCount(),
                    t.openCount(),
                    t.overdueCount(),
                    f == null ? null : f.totalRxCount(),
                    f == null ? null : f.pickedUpRxCount(),
                    f == null ? null : f.notPickedUpRxCount(),
                    f == null ? null : f.uniquePatientCount(),
                    f == null ? null : f.totalRevenue(),
                    pay == null ? null : pay.insurancePaidAmount(),
                    pay == null ? null : pay.patientCopayAmount(),
                    rCounts == null ? null : rCounts.today(),
                    rCounts == null ? null : rCounts.tomorrow(),
                    rCounts == null ? null : rCounts.thisWeek(),
                    storeReviews
            );
            stores.add(new DashboardResponse.Store(key, pharmacy.displayName(), status, storeMetrics));
        }

        String dataStatus = activity.isEmpty() ? "NO_DATA"
                : partial || activity.size() < pharmacies.size() ? "PARTIAL" : "AVAILABLE";
        DashboardResponse.Metrics totals = new DashboardResponse.Metrics(
                activity.isEmpty() ? null : eventCount,
                activity.isEmpty() ? null : billedCount,
                activity.isEmpty() ? null : rejectedCount,
                activity.isEmpty() ? null : reversedCount,
                openTasks,
                overdueTasks,
                hasFills ? totalRxs : null,
                hasFills ? pickedUpRxs : null,
                hasFills ? notPickedUpRxs : null,
                hasFills ? uniquePatients : null,
                hasFills ? totalRevenue : null,
                hasPayments ? totalInsPaid : null,
                hasPayments ? totalPatCopay : null,
                hasRefills ? dueToday : null,
                hasRefills ? dueTomorrow : null,
                hasRefills ? dueThisWeek : null,
                openReviews
        );
        return new DashboardResponse(dashboardId, now,
                new DashboardResponse.Filters(start, end, pharmacyKey), dataStatus,
                latestBusinessDate, latestImportedAt, totals, stores, trend, topDrugs, topPayers);
    }

    /**
     * Loads Refills Due snapshots defensively so an unmigrated or empty staging table degrades
     * gracefully to null refill counts instead of failing the entire dashboard response.
     */
    private Map<String, RefillsDueSnapshot> loadRefillsSafely(
            PlatformUserDetails user,
            List<String> keys,
            Instant now
    ) {
        if (keys.isEmpty() || refillsDueRepository == null) {
            return Map.of();
        }
        try {
            return nonNullList(refillsDueRepository.findSnapshots(user, keys, now)).stream()
                    .collect(Collectors.toMap(RefillsDueSnapshot::pharmacyKey, Function.identity(), (a, b) -> a));
        } catch (DataAccessException failure) {
            log.warn("Refills Due snapshot unavailable for tenant {} ({})",
                    user.tenantId(), failure.getClass().getSimpleName());
            return Map.of();
        }
    }

    /** Resolves all pharmacies the caller can view, optionally narrowing to a single pharmacyKey (404 if absent). */
    private List<PharmacyResponse> resolveScopedPharmacies(PlatformUserDetails user, String pharmacyKey) {
        List<PharmacyResponse> pharmacies = pharmacyRepository.findAccessible(user);
        if (pharmacyKey != null) {
            pharmacies = pharmacies.stream().filter(p -> p.pharmacyKey().equals(pharmacyKey)).toList();
            if (pharmacies.isEmpty()) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Pharmacy not found");
            }
        }
        return pharmacies;
    }

    /** Enforces a bounded 1..366 day query window to prevent inverted or unbounded dashboard scans. */
    private static void validateDateRange(LocalDate start, LocalDate end) {
        if (start.isAfter(end) || start.isBefore(end.minusDays(365))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Date range must be 1-366 days");
        }
    }

    /** Throws AccessDeniedException unless the authenticated user holds at least one allowed permission. */
    private static void requireAnyPermission(PlatformUserDetails user, Set<String> allowed, String message) {
        if (user == null || user.permissions().stream().noneMatch(allowed::contains)) {
            throw new AccessDeniedException(message);
        }
    }

    private static <K, V> Map<K, V> nonNullMap(Map<K, V> value) {
        return value == null ? Map.of() : value;
    }

    private static <T> List<T> nonNullList(List<T> value) {
        return value == null ? List.of() : value;
    }
}
