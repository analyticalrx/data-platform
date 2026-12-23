package com.analyticalrx.dataplatform.reportupload.service;

import com.analyticalrx.dataplatform.reportupload.RxFilledSummaryParser;
import com.analyticalrx.dataplatform.reportupload.model.ParsedReport;
import com.analyticalrx.dataplatform.reportupload.validation.ReportHeaderValidator;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Optional;
import java.util.Set;

public final class RxFilledSummaryPdfParser implements ReportParser {

    private static final List<String> HEADERS = List.of(
            "Ins",
            "Rx Count",
            "Amount",
            "Copay",
            "Tot. Pats",
            "Profit",
            "SDRA(MFP):$"
    );

    private final RxFilledSummaryParser parser =
            new RxFilledSummaryParser();

    @Override
    public Optional<ParsedReport> parse(
            InputStream report,
            Set<String> expectedHeaders) throws IOException {

        if (!ReportHeaderValidator.matches(
                HEADERS, expectedHeaders)) {

            return Optional.empty();
        }

        try {
            List<List<String>> rows = parser.parse(report)
                    .stream()
                    .map(row -> List.of(
                            row.insurance(),
                            row.rxCount(),
                            row.amount(),
                            row.copay(),
                            row.totalPatients(),
                            row.profit(),
                            row.sdraMfp()
                    ))
                    .toList();

            return Optional.of(
                    new ParsedReport(HEADERS, rows));

        } catch (IllegalArgumentException invalid) {

            return Optional.empty();
        }
    }
}
