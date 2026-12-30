package com.analyticalrx.dataplatform.reportupload;

import com.analyticalrx.dataplatform.auth.access.TenantSchemaResolver;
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
import java.math.BigDecimal;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

@Component
public class RefillsDueWorkflow implements ReportUploadWorkflow {

    private static final Set<String> REQUIRED_HEADERS = Set.of("NDC", "RefDuedate", "Quant", "DAYS");
    private static final Pattern NDC = Pattern.compile("[0-9]{11}");
    private static final Pattern QUANTITY = Pattern.compile("[0-9]{1,9}(?:\\.[0-9]{1,3})?");
    private static final DateTimeFormatter EXPORT_DATE_FORMAT = DateTimeFormatter.ofPattern("MM/dd/uuuu", Locale.ROOT)
            .withResolverStyle(ResolverStyle.STRICT);
    private static final CSVFormat REFILLS_DUE_FORMAT = CSVFormat.TDF.builder()
            .setHeader()
            .setSkipHeaderRecord(true)
            .setAllowMissingColumnNames(false)
            .setDuplicateHeaderMode(DuplicateHeaderMode.DISALLOW)
            .setTrim(true)
            .get();

    private final JdbcTemplate jdbc;
    private final TenantSchemaResolver tenantSchemas;

    public RefillsDueWorkflow(JdbcTemplate jdbc, TenantSchemaResolver tenantSchemas) {
        this.jdbc = jdbc;
        this.tenantSchemas = tenantSchemas;
    }

    @Override
    public String reportType() {
        return "REFILLS_DUE";
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public ReportUploadResult process(UploadReceipt receipt, InputStream report) throws IOException {
        List<RefillRow> rows;
        try {
            rows = readRows(report);
        } catch (InvalidReport invalid) {
            return new ReportUploadResult.Rejected(invalid.code);
        }

        String schema = tenantSchemas.findActiveSchemaName(receipt.tenantId());
        String sql = """
                insert into %s.stg_primerx_refills_due
                    (upload_id, source_row_number, tenant_id, pharmacy_key, ndc, refill_due_at, quantity, days_supply,
                     reported_due_date)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """.formatted(schema);

        for (RefillRow row : rows) {
            int inserted = jdbc.update(sql, receipt.uploadId(), row.sourceRowNumber(),
                    receipt.tenantId(), receipt.pharmacyKey(), row.ndc(), row.dueAt(), row.quantity(), row.daysSupply(),
                    row.reportedDueDate());
            if (inserted != 1) {
                throw new IllegalStateException("Could not insert Refills Due row " + row.sourceRowNumber());
            }
        }
        return new ReportUploadResult.Processed(rows.size());
    }

    private static List<RefillRow> readRows(InputStream report) throws IOException {
        // The scheduler owns the S3 stream. The reader only closes its parsing wrappers.
        InputStream input = BOMInputStream.builder()
                .setInputStream(CloseShieldInputStream.wrap(report))
                .get();
        try (CSVParser parser = REFILLS_DUE_FORMAT.parse(new InputStreamReader(input, StandardCharsets.UTF_8.newDecoder()))) {
            if (!parser.getHeaderNames().containsAll(REQUIRED_HEADERS)) {
                throw new InvalidReport(ReportUploadResult.ErrorCode.INVALID_LAYOUT);
            }

            List<RefillRow> rows = new ArrayList<>();
            for (CSVRecord record : parser) {
                if (!record.isConsistent()) {
                    throw new InvalidReport(ReportUploadResult.ErrorCode.INVALID_LAYOUT);
                }
                rows.add(readRow(record, rows.size() + 1L));
            }
            return rows;
        } catch (CSVException | CharacterCodingException | IllegalArgumentException invalid) {
            throw new InvalidReport(ReportUploadResult.ErrorCode.INVALID_LAYOUT);
        } catch (UncheckedIOException failure) {
            IOException cause = failure.getCause();
            if (cause instanceof CSVException || cause instanceof CharacterCodingException) {
                throw new InvalidReport(ReportUploadResult.ErrorCode.INVALID_LAYOUT);
            }
            throw cause;
        }
    }

    private static RefillRow readRow(CSVRecord record, long sourceRowNumber) {
        String ndc = record.get("NDC");
        String quantityText = record.get("Quant");
        if (!NDC.matcher(ndc).matches() || !QUANTITY.matcher(quantityText).matches()) {
            throw new InvalidReport(ReportUploadResult.ErrorCode.INVALID_REPORT_DATA);
        }

        try {
            String dueDateValue = record.get("RefDuedate");
            LocalDate reportedDueDate = dueDateValue.contains("/") ? LocalDate.parse(dueDateValue, EXPORT_DATE_FORMAT) : null;
            OffsetDateTime dueAt = reportedDueDate == null
                    ? OffsetDateTime.parse(dueDateValue)
                    : reportedDueDate.atStartOfDay().atOffset(ZoneOffset.UTC);
            BigDecimal quantity = new BigDecimal(quantityText);
            int daysSupply = Integer.parseInt(record.get("DAYS"));
            if (quantity.signum() <= 0 || daysSupply < 0) {
                throw new InvalidReport(ReportUploadResult.ErrorCode.INVALID_REPORT_DATA);
            }
            return new RefillRow(sourceRowNumber, ndc, dueAt, quantity, daysSupply, reportedDueDate);
        } catch (DateTimeParseException | NumberFormatException invalid) {
            throw new InvalidReport(ReportUploadResult.ErrorCode.INVALID_REPORT_DATA);
        }
    }

    private record RefillRow(long sourceRowNumber, String ndc, OffsetDateTime dueAt, BigDecimal quantity, int daysSupply,
                             LocalDate reportedDueDate) {
    }

    private static final class InvalidReport extends RuntimeException {
        private final ReportUploadResult.ErrorCode code;

        private InvalidReport(ReportUploadResult.ErrorCode code) {
            this.code = code;
        }
    }
}
