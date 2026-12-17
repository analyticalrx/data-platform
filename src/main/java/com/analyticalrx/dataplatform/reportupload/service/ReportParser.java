package com.analyticalrx.dataplatform.reportupload.service;

import com.analyticalrx.dataplatform.reportupload.model.ParsedReport;

import java.io.IOException;
import java.io.InputStream;
import java.util.Optional;
import java.util.Set;

public interface ReportParser {

    Optional<ParsedReport> parse(
            InputStream report,
            Set<String> expectedHeaders) throws IOException;
}