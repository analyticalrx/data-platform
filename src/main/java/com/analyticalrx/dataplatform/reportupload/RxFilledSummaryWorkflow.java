package com.analyticalrx.dataplatform.reportupload;

import com.analyticalrx.dataplatform.reportupload.model.ReportDefinition;
import com.analyticalrx.dataplatform.reportupload.service.RxFilledSummaryPdfParser;
import com.analyticalrx.dataplatform.reportupload.service.ReportParser;
import com.analyticalrx.dataplatform.reportupload.service.ReportProcessingService;

import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;

@Component
public class RxFilledSummaryWorkflow implements ReportUploadWorkflow {

    private final ReportProcessingService reportProcessingService;

    private final ReportParser pdfParser =
            new RxFilledSummaryPdfParser();

    public RxFilledSummaryWorkflow(
            ReportProcessingService reportProcessingService) {

        this.reportProcessingService = reportProcessingService;
    }

    @Override
    public String reportType() {
        return ReportDefinition.RX_FILLED_SUMMARY.reportType();
    }

    @Override
    public ReportUploadResult process(
            UploadReceipt receipt,
            InputStream report) throws IOException {

        return reportProcessingService.process(
                ReportDefinition.RX_FILLED_SUMMARY,
                receipt,
                report,
                pdfParser);
    }
}