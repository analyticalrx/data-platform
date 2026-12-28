package com.analyticalrx.dataplatform.reportupload.validation;

import com.analyticalrx.dataplatform.reportupload.service.ReportParser.ValidationCode;
import com.analyticalrx.dataplatform.reportupload.service.ReportParser.ValidationIssue;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

public final class ReportHeaderValidator {

    private ReportHeaderValidator() {
    }

    public static List<ValidationIssue> validate(
            List<String> actualHeaders,
            Set<String> expectedHeaders) {

        List<ValidationIssue> issues = new ArrayList<>();
        Set<String> seenHeaders = new HashSet<>();

        for (int i = 0; i < actualHeaders.size(); i++) {

            String header = actualHeaders.get(i);
            int position = i + 1;

            if (header.isBlank()) {

                issues.add(new ValidationIssue(
                        ValidationCode.EMPTY_HEADER,
                        1L,
                        "Empty header at column " + position));

                continue;
            }

            if (!expectedHeaders.contains(header)) {

                issues.add(new ValidationIssue(
                        ValidationCode.UNEXPECTED_HEADER,
                        1L,
                        "Unexpected header at column " + position));
            }

            if (!seenHeaders.add(header)) {

                String description =
                        expectedHeaders.contains(header)
                                ? header
                                : "unrecognized header";

                issues.add(new ValidationIssue(
                        ValidationCode.DUPLICATE_HEADER,
                        1L,
                        "Duplicate header " + description
                                + " at column " + position));
            }
        }

        Set<String> missingHeaders =
                new TreeSet<>(expectedHeaders);

        missingHeaders.removeAll(seenHeaders);

        if (!missingHeaders.isEmpty()) {

            issues.addFirst(new ValidationIssue(
                    ValidationCode.MISSING_HEADER,
                    1L,
                    "Required headers missing: " + missingHeaders));
        }

        return List.copyOf(issues);
    }
}