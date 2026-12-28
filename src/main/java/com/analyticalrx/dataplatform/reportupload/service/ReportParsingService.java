package com.analyticalrx.dataplatform.reportupload.service;

import com.analyticalrx.dataplatform.reportupload.model.ParsedReport;
import com.analyticalrx.dataplatform.reportupload.validation.ReportHeaderValidator;

import org.apache.commons.csv.CSVException;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;
import org.apache.commons.io.input.BOMInputStream;
import org.apache.commons.io.input.CloseShieldInputStream;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Set;

@Service
public class ReportParsingService implements ReportParser {

    private static final CSVFormat TSV_FORMAT =
            CSVFormat.TDF.builder()
                    .setIgnoreEmptyLines(false)
                    .setIgnoreSurroundingSpaces(false)
                    .get();

    @Override
    public Result parse(
            InputStream report,
            Set<String> expectedHeaders) throws IOException {

        long nextRecordNumber = 1L;

        try (InputStream input = BOMInputStream.builder()
                .setInputStream(
                        CloseShieldInputStream.wrap(report))
                .get();

             CSVParser parser = TSV_FORMAT.parse(
                     new InputStreamReader(
                             input,
                             StandardCharsets.UTF_8.newDecoder()))) {

            Iterator<CSVRecord> records = parser.iterator();

            if (!records.hasNext()) {

                return invalidLayout(
                        ValidationCode.MISSING_HEADER_ROW,
                        1L,
                        "The report does not contain a header record");
            }

            List<String> headers =
                    records.next().toList();

            List<ValidationIssue> headerIssues =
                    ReportHeaderValidator.validate(
                            headers,
                            expectedHeaders);

            if (!headerIssues.isEmpty()) {
                return new InvalidLayout(headerIssues);
            }

            List<List<String>> rows = new ArrayList<>();

            nextRecordNumber = 2L;

            while (records.hasNext()) {

                CSVRecord record = records.next();

                if (record.size() != headers.size()) {

                    return invalidLayout(
                            ValidationCode.INVALID_ROW_WIDTH,
                            record.getRecordNumber(),
                            "Expected " + headers.size()
                                    + " columns but found "
                                    + record.size());
                }

                rows.add(record.toList());

                nextRecordNumber =
                        record.getRecordNumber() + 1;
            }

            return new Success(
                    new ParsedReport(headers, rows));

        } catch (UncheckedIOException failure) {

            return handleReadFailure(
                    failure.getCause(),
                    nextRecordNumber);

        } catch (IOException failure) {

            return handleReadFailure(
                    failure,
                    nextRecordNumber);
        }
    }

    private Result handleReadFailure(
            IOException failure,
            long nextRecordNumber) throws IOException {

        if (failure instanceof CharacterCodingException) {

            return invalidLayout(
                    ValidationCode.INVALID_ENCODING,
                    null,
                    "Report contains invalid UTF-8 encoded content");
        }

        if (failure instanceof CSVException) {

            return invalidLayout(
                    ValidationCode.MALFORMED_TSV,
                    nextRecordNumber,
                    "Invalid tab-delimited record structure "
                            + "while reading the report");
        }

        // A technical input-stream failure is not an
        // invalid report layout.
        throw failure;
    }

    private InvalidLayout invalidLayout(
            ValidationCode code,
            Long recordNumber,
            String message) {

        return new InvalidLayout(
                List.of(new ValidationIssue(
                        code,
                        recordNumber,
                        message)));
    }
}