
package com.analyticalrx.dataplatform.reportupload;

import com.analyticalrx.dataplatform.auth.repository.TenantRegistryRepository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.stream.Collectors;

@Component
public class DrugDispensedWorkflow implements ReportUploadWorkflow {

    private final JdbcTemplate jdbc;
    private final TenantRegistryRepository tenants;

    public DrugDispensedWorkflow(
            JdbcTemplate jdbc,
            TenantRegistryRepository tenants) {
        this.jdbc = jdbc;
        this.tenants = tenants;
    }

    @Override
    public String reportType() {
        return "DRUG_DISPENSED";
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public ReportUploadResult process(
            UploadReceipt receipt,
            InputStream report) throws IOException {

        List<String[]> rows = new ArrayList<>();
        String[] headers;

        // Read all 63 original report headers and rows.
        BufferedReader reader = new BufferedReader(
                new InputStreamReader(report, StandardCharsets.UTF_8));

        String headerLine = reader.readLine();

        if (headerLine == null) {
            return new ReportUploadResult.Rejected(
                    ReportUploadResult.ErrorCode.INVALID_LAYOUT);
        }

        headers = headerLine.replaceFirst("^\uFEFF", "")
                .split("\t", -1);

        if (headers.length != 63
                || new HashSet<>(Arrays.asList(headers)).size() != 63
                || Arrays.stream(headers).anyMatch(
                        h -> !h.matches("[A-Za-z][A-Za-z0-9_]*"))) {

            return new ReportUploadResult.Rejected(
                    ReportUploadResult.ErrorCode.INVALID_LAYOUT);
        }

        String line;

        while ((line = reader.readLine()) != null) {
            String[] values = line.split("\t", -1);

            if (values.length != 63) {
                return new ReportUploadResult.Rejected(
                        ReportUploadResult.ErrorCode.INVALID_LAYOUT);
            }

            rows.add(values);
        }

        // Find the correct tenant schema.
        String schema = tenants.findActiveSchemaName(receipt.tenantId())
                .orElseThrow();

        if (!schema.matches("tenant_[a-z0-9_]+")) {
            throw new IllegalStateException("Invalid tenant schema");
        }

        // Keep original report header names.
        String columns = Arrays.stream(headers)
                .map(h -> "\"" + h + "\"")
                .collect(Collectors.joining(", "));

        String placeholders = String.join(
                ", ", Collections.nCopies(67, "?"));

        String sql = "INSERT INTO " + schema
                + ".stg_primerx_drug_dispensed "
                + "(upload_id, source_row_number, tenant_id, "
                + "pharmacy_key, " + columns + ") "
                + "VALUES (" + placeholders + ")";

        // Insert every report row.
        for (int i = 0; i < rows.size(); i++) {

            Object[] values = new Object[67];

            values[0] = receipt.uploadId();
            values[1] = (long) i + 2;
            values[2] = receipt.tenantId();
            values[3] = receipt.pharmacyKey();

            System.arraycopy(rows.get(i), 0, values, 4, 63);

            int inserted = jdbc.update(sql, values);

            if (inserted != 1) {
                throw new IllegalStateException("Row insert failed");
            }
        }

        return new ReportUploadResult.Processed(rows.size());
    }
}
