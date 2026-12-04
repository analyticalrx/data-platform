
package com.analyticalrx.dataplatform.reportupload.service;

import java.util.List;

import org.springframework.stereotype.Service;

import com.analyticalrx.dataplatform.reportupload.ReportUploadWorkflow;

@Service
public class EnabledReportService {

    private final List<ReportUploadWorkflow> workflows;

    public EnabledReportService(
            List<ReportUploadWorkflow> workflows) {
        this.workflows = workflows;
    }

    public List<String> getEnabledReports() {
        return workflows.stream()
                .map(ReportUploadWorkflow::reportType)
                .distinct()
                .sorted()
                .toList();
    }

    public boolean isEnabled(String reportType) {
        return getEnabledReports().contains(reportType);
    }
}
