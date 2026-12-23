package com.analyticalrx.dataplatform.reportupload.service;

import com.analyticalrx.dataplatform.reportupload.model.ParsedReport;
import com.analyticalrx.dataplatform.reportupload.validation.ReportHeaderValidator;

import org.apache.commons.csv.CSVException;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;
import org.apache.commons.csv.DuplicateHeaderMode;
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
import java.util.List;
import java.util.Optional;
import java.util.Set;

@Service
public class ReportParsingService implements ReportParser {

    private static final CSVFormat TSV_FORMAT =
            CSVFormat.TDF.builder()
                    .setHeader()
                    .setSkipHeaderRecord(true)
                    .setDuplicateHeaderMode(
                            DuplicateHeaderMode.DISALLOW)
                    .setAllowMissingColumnNames(false)
                    .setIgnoreEmptyLines(false)
                    .setIgnoreSurroundingSpaces(false)
                    .get();

    @Override
    public Optional<ParsedReport> parse(
            InputStream report,
            Set<String> expectedHeaders) throws IOException {

        try (InputStream input = BOMInputStream.builder()
                .setInputStream(
                        CloseShieldInputStream.wrap(report))
                .get();

             CSVParser parser = TSV_FORMAT.parse(
                     new InputStreamReader(
                             input,
                             StandardCharsets.UTF_8.newDecoder()))) {

            List<String> headers = parser.getHeaderNames();

            if (!ReportHeaderValidator.matches(
                    headers, expectedHeaders)) {

                return Optional.empty();
            }

            List<List<String>> rows = new ArrayList<>();

            for (CSVRecord record : parser) {

                if (!record.isConsistent()) {
                    return Optional.empty();
                }

                rows.add(record.toList());
            }

            return Optional.of(
                    new ParsedReport(headers, rows));

        } catch (CSVException
                 | CharacterCodingException
                 | IllegalArgumentException invalid) {

            return Optional.empty();

        } catch (UncheckedIOException failure) {

            IOException cause = failure.getCause();

            if (cause instanceof CSVException
                    || cause instanceof CharacterCodingException) {

                return Optional.empty();
            }

            throw cause;
        }
    }
}