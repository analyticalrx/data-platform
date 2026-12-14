
package com.analyticalrx.dataplatform.reportupload;

import com.analyticalrx.dataplatform.auth.repository.TenantRegistryRepository;

import org.apache.commons.csv.CSVException;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;
import org.apache.commons.csv.DuplicateHeaderMode;
import org.apache.commons.io.input.BOMInputStream;
import org.apache.commons.io.input.CloseShieldInputStream;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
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

    private static final CSVFormat DRUG_DISPENSED_TSV = CSVFormat.TDF.builder()
            .setHeader()
            .setSkipHeaderRecord(true)
            .setDuplicateHeaderMode(DuplicateHeaderMode.DISALLOW)
            .setAllowMissingColumnNames(false)
            .setIgnoreEmptyLines(false)
            .setIgnoreSurroundingSpaces(false)
            .get();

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
        Map<String, Integer> reportPositions = new HashMap<>();

        InputStream input = BOMInputStream.builder()
                .setInputStream(CloseShieldInputStream.wrap(report))
                .get();

        try (CSVParser parser = DRUG_DISPENSED_TSV.parse(
                new InputStreamReader(input, StandardCharsets.UTF_8.newDecoder()))) {
            List<String> headers = parser.getHeaderNames();
            if (headers.size() != EXPECTED_HEADER_SET.size()
                    || !EXPECTED_HEADER_SET.equals(new HashSet<>(headers))) {
                return invalidLayout();
            }

            for (int i = 0; i < headers.size(); i++) {
                reportPositions.put(headers.get(i), i);
            }

            for (CSVRecord record : parser) {
                if (!record.isConsistent()) {
                    return invalidLayout();
                }
                rows.add(record.values());
            }
        } catch (CSVException | CharacterCodingException | IllegalArgumentException invalid) {
            return invalidLayout();
        } catch (UncheckedIOException failure) {
            IOException cause = failure.getCause();
            if (cause instanceof CSVException || cause instanceof CharacterCodingException) {
                return invalidLayout();
            }
            throw cause;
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
