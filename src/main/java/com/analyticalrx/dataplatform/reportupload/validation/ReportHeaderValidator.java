package com.analyticalrx.dataplatform.reportupload.validation;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

public final class ReportHeaderValidator {

    private ReportHeaderValidator() {
    }

    public static boolean matches(
            List<String> actualHeaders,
            Set<String> expectedHeaders) {

        return actualHeaders.size() == expectedHeaders.size()
                && expectedHeaders.equals(
                        new HashSet<>(actualHeaders));
    }
}