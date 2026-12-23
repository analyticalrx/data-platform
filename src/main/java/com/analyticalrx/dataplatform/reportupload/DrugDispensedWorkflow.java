package com.analyticalrx.dataplatform.reportupload;

import com.analyticalrx.dataplatform.reportupload.model.ReportDefinition;
import com.analyticalrx.dataplatform.reportupload.service.ReportProcessingService;

import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;

@Component
public class DrugDispensedWorkflow implements ReportUploadWorkflow {

    private final ReportProcessingService reportProcessingService;

    public DrugDispensedWorkflow(
            ReportProcessingService reportProcessingService) {

        this.reportProcessingService = reportProcessingService;
    }

    @Override
    public String reportType() {
        return ReportDefinition.DRUG_DISPENSED.reportType();
    }

    @Override
    public ReportUploadResult process(
            UploadReceipt receipt,
            InputStream report) throws IOException {

        return reportProcessingService.process(
                ReportDefinition.DRUG_DISPENSED,
                receipt,
                report);
    }
}