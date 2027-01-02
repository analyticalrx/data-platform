package com.analyticalrx.dataplatform.dashboard.model;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

public record DashboardResponse(
        String dashboardId,
        Instant generatedAt,
        Filters filters,
        String dataStatus,
        LocalDate latestBusinessDate,
        Instant latestImportedAt,
        Metrics totals,
        List<Store> stores,
        List<TrendPoint> trend,
        List<TopDrugSummary> topDrugs,
        List<PayerSummary> topPayers
) {
    public record Filters(LocalDate startDate, LocalDate endDate, String pharmacyKey) {}

    public record Metrics(
            Long eventCount,
            Long billedEventCount,
            Long rejectedEventCount,
            Long reversedEventCount,
            long openTaskCount,
            long overdueTaskCount,
            Long totalRxCount,
            Long pickedUpRxCount,
            Long notPickedUpRxCount,
            Long uniquePatientCount,
            BigDecimal totalRevenue,
            BigDecimal insurancePaidAmount,
            BigDecimal patientCopayAmount,
            Long refillsDueToday,
            Long refillsDueTomorrow,
            Long refillsDueThisWeek,
            long openIdentityReviewCount
    ) {}

    public record Store(String pharmacyKey, String displayName, String dataStatus, Metrics metrics) {}

    public record TrendPoint(LocalDate date, long eventCount) {}

    public record TopDrugSummary(
            String ndc,
            String drugName,
            long fillCount,
            BigDecimal totalQuantity,
            BigDecimal totalRevenue
    ) {}

    public record PayerSummary(
            String payerName,
            String payerBin,
            String payerPcn,
            long claimCount,
            BigDecimal billedAmount,
            BigDecimal paidAmount,
            BigDecimal copayAmount
    ) {}
}
