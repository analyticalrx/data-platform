package com.analyticalrx.dataplatform.reportupload.service;

import java.util.List;

import org.springframework.stereotype.Service;

import com.analyticalrx.dataplatform.reportupload.ReportUploadWorkflow;

@Service
public class EnabledReportService {

    private final List<String> enabledReports;

    public EnabledReportService(List<ReportUploadWorkflow> workflows) {
        this.enabledReports = workflows.stream()
                .map(ReportUploadWorkflow::reportType)
                .sorted()
                .toList();
    }

    public List<String> getEnabledReports() {
        return enabledReports;
    }

    public boolean isEnabled(String reportType) {
        return enabledReports.contains(reportType);
    }
}
