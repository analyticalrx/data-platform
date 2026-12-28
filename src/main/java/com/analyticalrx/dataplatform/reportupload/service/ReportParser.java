package com.analyticalrx.dataplatform.reportupload.service;

import com.analyticalrx.dataplatform.reportupload.model.ParsedReport;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Objects;
import java.util.Set;

public interface ReportParser {

    Result parse(
            InputStream report,
            Set<String> expectedHeaders) throws IOException;

    sealed interface Result permits Success, InvalidLayout {
    }

    record Success(ParsedReport report) implements Result {

        public Success {
            Objects.requireNonNull(report);
        }
    }

    record InvalidLayout(
            List<ValidationIssue> issues) implements Result {

        public InvalidLayout {
            issues = List.copyOf(issues);
        }
    }

    record ValidationIssue(
            ValidationCode code,
            Long recordNumber,
            String message) {

        public ValidationIssue {
            Objects.requireNonNull(code);
            Objects.requireNonNull(message);
        }
    }

    enum ValidationCode {

        MISSING_HEADER_ROW,
        MISSING_HEADER,
        UNEXPECTED_HEADER,
        DUPLICATE_HEADER,
        EMPTY_HEADER,
        INVALID_ROW_WIDTH,
        INVALID_ENCODING,
        MALFORMED_TSV
    }
}