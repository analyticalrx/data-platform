package com.analyticalrx.dataplatform.reportupload;

import com.analyticalrx.dataplatform.auth.access.TenantSchemaResolver;
import org.apache.commons.csv.CSVException;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;
import org.apache.commons.io.input.BOMInputStream;
import org.apache.commons.io.input.CloseShieldInputStream;
import org.springframework.jdbc.core.JdbcTemplate;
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

abstract class PrescriptionCsvWorkflow implements ReportUploadWorkflow {
    // PrimeRx repeats the labels before the detail values in every logical CSV record.
    enum Layout {
        RXS_NOT_PICKED_UP("stg_primerx_rxs_not_picked_up", "Page#:", "Rxs Not Picked Up Report from Date ",
                8, 40, List.of("Patient Name", "Phone#", "RX#", "Rf", "DATEF", "Drug Name", "Qty",
                "Dys", "Ins", "Prescriber", "Ins Paid", "Pat.Pay", "Price", "PH")),
        RXS_BY_PRESCRIBER("stg_primerx_rxs_by_prescriber", "Page:", "Rx Filled Report By Prescriber ",
                6, 36, List.of("PrescriberName", "RX#", "Ref#", "Fill Date", "PatientName",
                "DrugName", "Qty", "Days", "Ins", "Price"));

        final String table;
        final String pageLabel;
        final String title;
        final int labelStart;
        final int width;
        final List<String> labels;
        final int quantityIndex;
        final int daysIndex;

        Layout(String table, String pageLabel, String title, int labelStart, int width, List<String> labels) {
            this.table = table;
            this.pageLabel = pageLabel;
            this.title = title;
            this.labelStart = labelStart;
            this.width = width;
            this.labels = labels;
            int valuesStart = labelStart + labels.size();
            quantityIndex = valuesStart + labels.indexOf("Qty");
            daysIndex = quantityIndex + 1;
        }

        boolean matches(CSVRecord row) {
            if (row.size() != width || !row.get(0).equals("Date:") || !row.get(3).equals(pageLabel)
                    || !row.get(5).startsWith(title)) {
                return false;
            }
            for (int i = 0; i < labels.size(); i++) {
                if (!labels.get(i).equals(row.get(labelStart + i).strip())) {
                    return false;
                }
            }
            if (this == RXS_NOT_PICKED_UP) {
                return row.get(6).startsWith("Drug :") && row.get(7).startsWith("Patient Type :")
                        && row.get(36).equals("Total Scripts:");
            }
            return row.get(26).equals("Total Scripts:") && row.get(28).equals("Total Patients:")
                    && row.get(31).matches("Report Totals:\\s+Total Scripts:")
                    && row.get(33).equals("Total Patients:");
        }
    }

    private static final Pattern QUANTITY = Pattern.compile("[0-9]{1,9}(?:\\.[0-9]{1,3})?");
    private final Layout layout;
    private final JdbcTemplate jdbc;
    private final TenantSchemaResolver schemas;

    PrescriptionCsvWorkflow(Layout layout, JdbcTemplate jdbc, TenantSchemaResolver schemas) {
        this.layout = layout;
        this.jdbc = jdbc;
        this.schemas = schemas;
    }

    @Override
    public String reportType() {
        return layout.name();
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
                if (!layout.matches(record)) {
                    return new ReportUploadResult.Rejected(INVALID_LAYOUT);
                }
                if (!names.getFirst().strip().equalsIgnoreCase(record.get(2).strip())) {
                    return new ReportUploadResult.Rejected(PHARMACY_MISMATCH);
                }
                String quantity = record.get(layout.quantityIndex).strip();
                int days = Integer.parseInt(record.get(layout.daysIndex).strip());
                if (!QUANTITY.matcher(quantity).matches() || days < 0) {
                    return new ReportUploadResult.Rejected(INVALID_REPORT_DATA);
                }
                rows.add(new Detail(record.getRecordNumber(), new BigDecimal(quantity), days));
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
                insert into %s.%s (upload_id, source_row_number, tenant_id, pharmacy_key, quantity, days_supply)
                values (?, ?, ?, ?, ?, ?)
                """.formatted(schema, layout.table);
        for (Detail row : rows) {
            if (jdbc.update(insert, receipt.uploadId(), row.number(), receipt.tenantId(),
                    receipt.pharmacyKey(), row.quantity(), row.days()) != 1) {
                throw new IllegalStateException("Prescription report insert failed");
            }
        }
        return new ReportUploadResult.Processed(rows.size());
    }

    private record Detail(long number, BigDecimal quantity, int days) {}
}
