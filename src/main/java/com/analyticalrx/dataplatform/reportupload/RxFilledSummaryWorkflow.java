package com.analyticalrx.dataplatform.reportupload;

import com.analyticalrx.dataplatform.auth.repository.TenantRegistryRepository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;

@Component
public class RxFilledSummaryWorkflow implements ReportUploadWorkflow {

    private final JdbcTemplate jdbc;
    private final TenantRegistryRepository tenants;

    private final RxFilledSummaryParser parser =
            new RxFilledSummaryParser();

    public RxFilledSummaryWorkflow(
            JdbcTemplate jdbc,
            TenantRegistryRepository tenants) {

        this.jdbc = jdbc;
        this.tenants = tenants;
    }

    @Override
    public String reportType() {
        return "RX_FILLED_SUMMARY";
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public ReportUploadResult process(
            UploadReceipt receipt,
            InputStream report) throws IOException {

        // Step 1: Parse and validate the entire report.
        List<RxFilledSummaryRow> rows;

        try {
            rows = parser.parse(report);
        } catch (IllegalArgumentException invalid) {
            return new ReportUploadResult.Rejected(
                    ReportUploadResult.ErrorCode.INVALID_LAYOUT
            );
        }

        // Step 2: Resolve the tenant schema.
        String schema = tenants
                .findActiveSchemaName(receipt.tenantId())
                .orElseThrow();

        // Step 3: Validate the schema name.
        if (!schema.matches("tenant_[a-z0-9_]+")) {
            throw new IllegalStateException(
                    "Invalid tenant schema");
        }

        // Step 4: Prepare the INSERT statement.
        String sql = """
                INSERT INTO %s.stg_primerx_rx_filled_summary (
                    upload_id,
                    source_row_number,
                    tenant_id,
                    pharmacy_key,
                    "Ins",
                    "Rx Count",
                    "Amount",
                    "Copay",
                    "Tot. Pats",
                    "Profit",
                    "SDRA(MFP):$"
                )
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """.formatted(schema);

        // Step 5: Insert all validated report rows.
        for (RxFilledSummaryRow row : rows) {

            int inserted = jdbc.update(
                    sql,
                    receipt.uploadId(),
                    row.sourceRowNumber(),
                    receipt.tenantId(),
                    receipt.pharmacyKey(),
                    row.insurance(),
                    row.rxCount(),
                    row.amount(),
                    row.copay(),
                    row.totalPatients(),
                    row.profit(),
                    row.sdraMfp()
            );

            if (inserted != 1) {
                throw new IllegalStateException(
                        "Rx Filled Summary row insert failed");
            }
        }

        // Step 6: Return the number of rows written.
        return new ReportUploadResult.Processed(rows.size());
    }
}
