package com.analyticalrx.dataplatform.reportupload;

import com.analyticalrx.dataplatform.utility.PdfParsingUtils;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class RxFilledSummaryParser {

    private static final String HEADER =
            "Ins Rx Count Amount Copay Tot. Pats Profit SDRA(MFP):$";

    private static final String MONEY =
            "(-?\\$(?:\\d{1,3}(?:,\\d{3})+|\\d+)\\.\\d{2})";

    private static final Pattern DATA_ROW = Pattern.compile(
            "^(.+?)\\s+" +
            "(\\d+)\\s+" +
            MONEY + "\\s+" +
            MONEY + "\\s+" +
            "(\\d+)\\s+" +
            MONEY + "\\s+" +
            MONEY + "$"
    );

    private static final Pattern TOTAL_ROWS =
            Pattern.compile("^Total rows:\\s*(\\d+)$");

    public List<RxFilledSummaryRow> parse(InputStream report)
            throws IOException {

        String text = PdfParsingUtils.extractText(report);

        List<RxFilledSummaryRow> rows = new ArrayList<>();

        boolean headerFound = false;
        boolean insideTable = false;
        Integer expectedRows = null;

        for (String rawLine : text.split("\\R")) {

            String line = rawLine.trim().replaceAll("\\s+", " ");

            if (line.isEmpty()) {
                continue;
            }

            if (line.equals(HEADER)) {
                headerFound = true;
                insideTable = true;
                continue;
            }

            if (line.matches(
                    "\\d{2}/\\d{2}/\\d{4} .+ Page#\\s*\\d+")) {
                insideTable = false;
                continue;
            }

            if (line.equals("Rx Filled Summary Report")
                    || line.matches(
                    "\\d{2}/\\d{2}/\\d{4} to \\d{2}/\\d{2}/\\d{4}")
                    || line.equals("Synthetic sample for development")) {
                continue;
            }

            Matcher totalMatcher = TOTAL_ROWS.matcher(line);

            if (totalMatcher.matches()) {
                if (expectedRows != null) {
                    throw new IllegalArgumentException(
                            "Duplicate report row count");
                }

                expectedRows = Integer.parseInt(totalMatcher.group(1));
                insideTable = false;
                continue;
            }

            Matcher matcher = DATA_ROW.matcher(line);

            if (!insideTable || !matcher.matches()) {
                throw new IllegalArgumentException(
                        "Invalid Rx Filled Summary layout");
            }

            // Validate numeric values before database insertion.
            Long.parseLong(matcher.group(2));
            validateMoney(matcher.group(3));
            validateMoney(matcher.group(4));
            Long.parseLong(matcher.group(5));
            validateMoney(matcher.group(6));
            validateMoney(matcher.group(7));

            rows.add(new RxFilledSummaryRow(
                    rows.size() + 1L,
                    matcher.group(1),
                    matcher.group(2),
                    matcher.group(3),
                    matcher.group(4),
                    matcher.group(5),
                    matcher.group(6),
                    matcher.group(7)
            ));
        }

        if (!headerFound || rows.isEmpty()) {
            throw new IllegalArgumentException(
                    "Missing report header or data rows");
        }

        if (expectedRows != null && expectedRows != rows.size()) {
            throw new IllegalArgumentException(
                    "Report row count mismatch");
        }

        return List.copyOf(rows);
    }

    private static void validateMoney(String value) {

        new BigDecimal(
                value.replace("$", "").replace(",", "")
        );
    }
}
