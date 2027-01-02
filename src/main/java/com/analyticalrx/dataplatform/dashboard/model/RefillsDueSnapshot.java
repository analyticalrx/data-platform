package com.analyticalrx.dataplatform.dashboard.model;

import java.time.Instant;
import java.time.LocalDate;

public record RefillsDueSnapshot(
        String pharmacyKey,
        String pharmacyName,
        Status status,
        String timeZone,
        LocalDate asOfDate,
        LocalDate weekEndsOn,
        Instant reportSubmittedAt,
        Counts counts
) {
    public enum Status {
        AVAILABLE,
        NO_REPORT,
        TIME_ZONE_UNAVAILABLE
    }

    public record Counts(long today, long tomorrow, long thisWeek) {}
}
