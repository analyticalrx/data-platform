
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
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

@Component
public class DrugDispensedWorkflow implements ReportUploadWorkflow {

    private static final List<String> EXPECTED_HEADERS = List.of(
            "BILLINS", "pattype", "RXNO", "NDC", "DATEF",
            "QUANT", "DAYS", "AMOUNT", "PFEE", "OTHFEE",
            "OTHAMT", "DISCOUNT", "STAX", "COPAY", "TOTAMT",
            "COMPOUND", "PHARMACIST", "Technician",
            "COPAYPAID", "DRGNAME", "DRGMADE", "DRGTYPE",
            "STRONG", "FORM", "UNITS", "DBrand", "QNTPACK",
            "UPRICE", "TREFILLS", "NREFILL", "LNAME",
            "FNAME", "ADDRSTR", "ADDRCT", "ADDRST",
            "ADDRZP", "PresAddr", "PHONE", "FACILITYCD",
            "PRESLNM", "PRESFNM", "QTY_ORD", "TotalCost",
            "GTotRxAmt", "RxPay_Amt", "TotInsAmt",
            "PatPaidAmt", "PriIns", "SecIns", "TerIns",
            "PriInsPaid", "SecInsPaid", "TerInsPaid",
            "BucketName", "Total", "RXCount", "PresPhone",
            "TotRxAmount", "DrugLotNo", "LotExpiryDate",
            "CompoundDrgName", "IOUReport", "PAYER_TYPE"
    );

    private static final Set<String> EXPECTED_HEADER_SET =
            Set.copyOf(EXPECTED_HEADERS);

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

        BufferedReader reader = new BufferedReader(
                new InputStreamReader(report, StandardCharsets.UTF_8));

        // Step 1: Read incoming report headers.
        String headerLine = reader.readLine();

        if (headerLine == null) {
            return invalidLayout();
        }

        String[] headers = headerLine
                .replaceFirst("^\uFEFF", "")
                .split("\t", -1);

        // Step 2: Validate missing, unexpected and duplicate headers.
        Set<String> incomingHeaderSet =
                new HashSet<>(Arrays.asList(headers));

        if (headers.length != EXPECTED_HEADERS.size()
                || incomingHeaderSet.size() != headers.length
                || !incomingHeaderSet.equals(EXPECTED_HEADER_SET)) {

            return invalidLayout();
        }

        // Step 3: Map each report header to its position.
        Map<String, Integer> reportPositions = new HashMap<>();

        for (int i = 0; i < headers.length; i++) {
            reportPositions.put(headers[i], i);
        }

        // Step 4: Read and validate all rows before inserting.
        List<String[]> rows = new ArrayList<>();

        String line;

        while ((line = reader.readLine()) != null) {
            String[] values = line.split("\t", -1);

            if (values.length != EXPECTED_HEADERS.size()) {
                return invalidLayout();
            }

            rows.add(values);
        }

        // Step 5: Resolve the tenant database schema.
        String schema = tenants
                .findActiveSchemaName(receipt.tenantId())
                .orElseThrow();

        if (!schema.matches("tenant_[a-z0-9_]+")) {
            throw new IllegalStateException("Invalid tenant schema");
        }

        // Step 6: Read actual database column names.
        List<String> dbColumns = jdbc.queryForList("""
                SELECT column_name
                FROM information_schema.columns
                WHERE table_schema = ?
                  AND table_name = 'stg_primerx_drug_dispensed'
                  AND column_name NOT IN (
                      'upload_id',
                      'source_row_number',
                      'tenant_id',
                      'pharmacy_key'
                  )
                ORDER BY ordinal_position
                """, String.class, schema);

        // Verify the database has the expected report columns.
        if (dbColumns.size() != EXPECTED_HEADERS.size()
                || !new HashSet<>(dbColumns)
                        .equals(EXPECTED_HEADER_SET)) {

            throw new IllegalStateException(
                    "Drug Dispensed database schema mismatch");
        }

        // Step 7: Build INSERT using PostgreSQL column names.
        String columns = dbColumns.stream()
                .map(name -> "\"" + name.replace("\"", "\"\"") + "\"")
                .collect(Collectors.joining(", "));

        String placeholders = String.join(
                ", ",
                Collections.nCopies(dbColumns.size() + 4, "?")
        );

        String sql = "INSERT INTO " + schema
                + ".stg_primerx_drug_dispensed "
                + "(upload_id, source_row_number, tenant_id, "
                + "pharmacy_key, " + columns + ") "
                + "VALUES (" + placeholders + ")";

        // Step 8: Insert rows in database column order.
        for (int i = 0; i < rows.size(); i++) {

            Object[] values = new Object[dbColumns.size() + 4];

            values[0] = receipt.uploadId();
            values[1] = (long) i + 2;
            values[2] = receipt.tenantId();
            values[3] = receipt.pharmacyKey();

            for (int j = 0; j < dbColumns.size(); j++) {

                String dbColumn = dbColumns.get(j);
                int reportIndex = reportPositions.get(dbColumn);

                values[j + 4] = rows.get(i)[reportIndex];
            }

            int inserted = jdbc.update(sql, values);

            if (inserted != 1) {
                throw new IllegalStateException(
                        "Drug Dispensed row insert failed");
            }
        }

        // Step 9: Return saved row count.
        return new ReportUploadResult.Processed(rows.size());
    }

    private ReportUploadResult invalidLayout() {
        return new ReportUploadResult.Rejected(
                ReportUploadResult.ErrorCode.INVALID_LAYOUT);
    }
}
