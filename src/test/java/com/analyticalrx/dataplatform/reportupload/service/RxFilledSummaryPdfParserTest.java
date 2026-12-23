package com.analyticalrx.dataplatform.reportupload.service;

import com.analyticalrx.dataplatform.reportupload.model.ParsedReport;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class RxFilledSummaryPdfParserTest {

    private final ReportParser parser = new RxFilledSummaryPdfParser();
    private static final List<String> HEADERS = List.of(
            "Ins",
            "Rx Count",
            "Amount",
            "Copay",
            "Tot. Pats",
            "Profit",
            "SDRA(MFP):$"
    );

    @Test
    void parsesValidPdfReport() throws Exception {

        try (InputStream input = getClass()
                .getResourceAsStream(
                        "/reportupload/rx-filled-summary.pdf")) {

            assertNotNull(input);

            var result = parser.parse(
                    input, Set.copyOf(HEADERS));

            assertTrue(result.isPresent());

            ParsedReport report = result.orElseThrow();

            assertEquals(HEADERS, report.headers());

            assertFalse(report.rows().isEmpty());

            for (List<String> row : report.rows()) {
                assertEquals(7, row.size());
            }
        }
    }

    @Test
    void rejectsIncorrectExpectedHeaders() throws Exception {

        try (InputStream input = getClass()
                .getResourceAsStream(
                        "/reportupload/rx-filled-summary.pdf")) {

            assertNotNull(input);

            var result = parser.parse(
                    input, Set.of("Invalid Header"));

            assertTrue(result.isEmpty());
        }
    }

    @Test
    void acceptsExpectedHeadersInDifferentOrder() throws Exception {

        try (InputStream input = getClass()
                .getResourceAsStream(
                        "/reportupload/rx-filled-summary.pdf")) {

            assertNotNull(input);

            var result = parser.parse(input, Set.of(
                    "Profit",
                    "Amount",
                    "Ins",
                    "Copay",
                    "Rx Count",
                    "SDRA(MFP):$",
                    "Tot. Pats"
            ));

            assertTrue(result.isPresent());
        }
    }
}
