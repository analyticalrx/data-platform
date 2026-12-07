package com.analyticalrx.dataplatform.reportupload.service;

import java.util.List;

import org.springframework.stereotype.Service;

@Service
public class EnabledReportService {

    private static final List<String> ENABLED_REPORTS = List.of(
            "DAILY_LOG",
            "REFILLS_DUE"
    );

    public List<String> getEnabledReports() {
        return ENABLED_REPORTS;
    }

    public boolean isEnabled(String reportType) {
        return ENABLED_REPORTS.contains(reportType);
    }
}
