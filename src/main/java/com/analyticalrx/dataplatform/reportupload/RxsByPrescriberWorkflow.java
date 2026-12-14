package com.analyticalrx.dataplatform.reportupload;

import com.analyticalrx.dataplatform.auth.access.TenantSchemaResolver;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.commons.csv.CSVException;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;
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
import java.math.BigDecimal;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import static com.analyticalrx.dataplatform.reportupload.ReportUploadResult.ErrorCode.*;

@Component
public class RxsByPrescriberWorkflow implements ReportUploadWorkflow {

    private static final ObjectMapper JSON = new ObjectMapper();

    // PrimeRx repeats the labels before the detail values in each logical CSV record.
    private static final List<String> EXPECTED_LABELS = List.of(
            "PrescriberName", "RX#", "Ref#", "Fill Date", "PatientName",
            "DrugName", "Qty", "Days", "Ins", "Price");
    private static final int LABEL_START_COLUMN = 6;
    private static final int QUANTITY_COLUMN = 22;
    private static final int DAYS_SUPPLY_COLUMN = 23;
    private static final Pattern QUANTITY = Pattern.compile("[0-9]{1,9}(?:\\.[0-9]{1,3})?");
    private final JdbcTemplate jdbc;
    private final TenantSchemaResolver schemas;

    public RxsByPrescriberWorkflow(JdbcTemplate jdbc, TenantSchemaResolver schemas) {
        this.jdbc = jdbc;
        this.schemas = schemas;
    }

    @Override
    public String reportType() {
        return "RXS_BY_PRESCRIBER";
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public ReportUploadResult process(UploadReceipt receipt, InputStream report) throws IOException {
        String schema = schemas.findActiveSchemaName(receipt.tenantId());
        String lookup = """
                select display_name from %s.pharmacy
                where tenant_id = ? and pharmacy_key = ? and status = 'active'
                """.formatted(schema);
        List<String> names = jdbc.queryForList(lookup, String.class, receipt.tenantId(), receipt.pharmacyKey());
        if (names.size() != 1 || names.getFirst().isBlank()) {
            return new ReportUploadResult.Rejected(PHARMACY_MISMATCH);
        }

        List<Detail> rows = new ArrayList<>();
        InputStream input = BOMInputStream.builder().setInputStream(CloseShieldInputStream.wrap(report)).get();
        try (CSVParser parser = CSVFormat.RFC4180.parse(
                new InputStreamReader(input, StandardCharsets.UTF_8.newDecoder()))) {
            for (CSVRecord record : parser) {
                if (!matchesLayout(record)) {
                    return new ReportUploadResult.Rejected(INVALID_LAYOUT);
                }
                if (!names.getFirst().strip().equalsIgnoreCase(record.get(2).strip())) {
                    return new ReportUploadResult.Rejected(PHARMACY_MISMATCH);
                }
                String quantity = record.get(QUANTITY_COLUMN).strip();
                int days = Integer.parseInt(record.get(DAYS_SUPPLY_COLUMN).strip());
                if (!QUANTITY.matcher(quantity).matches() || days < 0) {
                    return new ReportUploadResult.Rejected(INVALID_REPORT_DATA);
                }
                // Keep each parsed cell in order, including headers, totals and empty values.
                String[] sourceCells = record.values();
                for (String cell : sourceCells) {
                    if (cell.indexOf(0) >= 0) {
                        return new ReportUploadResult.Rejected(INVALID_REPORT_DATA);
                    }
                }
                rows.add(new Detail(record.getRecordNumber(), new BigDecimal(quantity), days,
                        JSON.writeValueAsString(sourceCells)));
            }
        } catch (NumberFormatException invalid) {
            return new ReportUploadResult.Rejected(INVALID_REPORT_DATA);
        } catch (CSVException | CharacterCodingException invalid) {
            return new ReportUploadResult.Rejected(INVALID_LAYOUT);
        } catch (UncheckedIOException failure) {
            if (failure.getCause() instanceof CSVException || failure.getCause() instanceof CharacterCodingException) {
                return new ReportUploadResult.Rejected(INVALID_LAYOUT);
            }
            throw failure.getCause();
        }
        if (rows.isEmpty()) {
            return new ReportUploadResult.Rejected(INVALID_LAYOUT);
        }

        String insert = """
                insert into %s.stg_primerx_rxs_by_prescriber
                    (upload_id, source_row_number, tenant_id, pharmacy_key, quantity, days_supply, source_cells)
                values (?, ?, ?, ?, ?, ?, cast(? as jsonb))
                """.formatted(schema);
        for (Detail row : rows) {
            if (jdbc.update(insert, receipt.uploadId(), row.number(), receipt.tenantId(),
                    receipt.pharmacyKey(), row.quantity(), row.days(), row.sourceCells()) != 1) {
                throw new IllegalStateException("Prescription report insert failed");
            }
        }
        return new ReportUploadResult.Processed(rows.size());
    }

    private static boolean matchesLayout(CSVRecord row) {
        if (row.size() != 36 || !row.get(0).equals("Date:") || !row.get(3).equals("Page:")
                || !row.get(5).startsWith("Rx Filled Report By Prescriber ")) {
            return false;
        }
        for (int index = 0; index < EXPECTED_LABELS.size(); index++) {
            if (!EXPECTED_LABELS.get(index).equals(row.get(LABEL_START_COLUMN + index).strip())) {
                return false;
            }
        }
        return row.get(26).equals("Total Scripts:") && row.get(28).equals("Total Patients:")
                && row.get(31).matches("Report Totals:\\s+Total Scripts:")
                && row.get(33).equals("Total Patients:");
    }

    private record Detail(long number, BigDecimal quantity, int days, String sourceCells) {
    }
}
