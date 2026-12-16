package com.analyticalrx.dataplatform.reportupload;

import com.analyticalrx.dataplatform.auth.access.TenantSchemaResolver;
import org.apache.commons.csv.CSVException;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;
import org.apache.commons.io.input.BOMInputStream;
import org.apache.commons.io.input.CloseShieldInputStream;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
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

    // PrimeRx repeats the labels before the detail values in each logical CSV record.
    private static final List<String> EXPECTED_LABELS = List.of(
            "PrescriberName", "RX#", "Ref#", "Fill Date", "PatientName",
            "DrugName", "Qty", "Days", "Ins", "Price");
    private static final int LABEL_START_COLUMN = 6;
    private static final int QUANTITY_COLUMN = 22;
    private static final int DAYS_SUPPLY_COLUMN = 23;
    private static final Pattern QUANTITY = Pattern.compile("[0-9]{1,9}(?:\\.[0-9]{1,3})?");
    private final NamedParameterJdbcTemplate jdbc;
    private final TenantSchemaResolver schemas;

    public RxsByPrescriberWorkflow(NamedParameterJdbcTemplate jdbc, TenantSchemaResolver schemas) {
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
                where tenant_id = :tenantId and pharmacy_key = :pharmacyKey and status = 'active'
                """.formatted(schema);
        List<String> names = jdbc.queryForList(lookup,
                new MapSqlParameterSource("tenantId", receipt.tenantId()).addValue("pharmacyKey", receipt.pharmacyKey()),
                String.class);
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
                for (String cell : record) {
                    if (cell.indexOf(0) >= 0) {
                        return new ReportUploadResult.Rejected(INVALID_REPORT_DATA);
                    }
                }
                rows.add(new Detail(record, new BigDecimal(quantity), days));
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
                    (upload_id, source_row_number, tenant_id, pharmacy_key, quantity, days_supply,
                     report_date, pharmacy_name, page_number, report_title,
                     prescriber_name, rx_number, refill_number, fill_date, patient_name, drug_name, quantity_text,
                     days_supply_text, insurance, price,
                     prescriber_total_scripts, prescriber_total_patients, prescriber_total_price,
                     report_total_scripts, report_total_patients, report_total_price)
                values (:upload_id, :source_row_number, :tenant_id, :pharmacy_key, :quantity, :days_supply,
                     :report_date, :pharmacy_name, :page_number, :report_title,
                     :prescriber_name, :rx_number, :refill_number, :fill_date, :patient_name, :drug_name,
                     :quantity_text, :days_supply_text, :insurance, :price,
                     :prescriber_total_scripts, :prescriber_total_patients, :prescriber_total_price,
                     :report_total_scripts, :report_total_patients, :report_total_price)
                """.formatted(schema);
        for (Detail row : rows) {
            if (jdbc.update(insert, stagingValues(receipt, row)) != 1) {
                throw new IllegalStateException("Prescription report insert failed");
            }
        }
        return new ReportUploadResult.Processed(rows.size());
    }

    private static MapSqlParameterSource stagingValues(UploadReceipt receipt, Detail row) {
        CSVRecord record = row.record();
        return new MapSqlParameterSource()
                .addValue("upload_id", receipt.uploadId())
                .addValue("source_row_number", record.getRecordNumber())
                .addValue("tenant_id", receipt.tenantId())
                .addValue("pharmacy_key", receipt.pharmacyKey())
                .addValue("quantity", row.quantity())
                .addValue("days_supply", row.days())
                .addValue("report_date", record.get(1))
                .addValue("pharmacy_name", record.get(2))
                .addValue("page_number", record.get(4))
                .addValue("report_title", record.get(5))
                .addValue("prescriber_name", record.get(16))
                .addValue("rx_number", record.get(17))
                .addValue("refill_number", record.get(18))
                .addValue("fill_date", record.get(19))
                .addValue("patient_name", record.get(20))
                .addValue("drug_name", record.get(21))
                .addValue("quantity_text", record.get(22))
                .addValue("days_supply_text", record.get(23))
                .addValue("insurance", record.get(24))
                .addValue("price", record.get(25))
                .addValue("prescriber_total_scripts", record.get(27))
                .addValue("prescriber_total_patients", record.get(29))
                .addValue("prescriber_total_price", record.get(30))
                .addValue("report_total_scripts", record.get(32))
                .addValue("report_total_patients", record.get(34))
                .addValue("report_total_price", record.get(35));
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

    private record Detail(CSVRecord record, BigDecimal quantity, int days) {
    }
}
