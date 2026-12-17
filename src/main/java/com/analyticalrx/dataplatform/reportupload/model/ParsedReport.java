package com.analyticalrx.dataplatform.reportupload.model;

import java.util.List;

public record ParsedReport(
        List<String> headers,
        List<List<String>> rows) {

    public ParsedReport {
        headers = List.copyOf(headers);
        rows = rows.stream()
                .map(List::copyOf)
                .toList();
    }
}