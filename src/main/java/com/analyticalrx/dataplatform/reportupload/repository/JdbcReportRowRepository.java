package com.analyticalrx.dataplatform.reportupload.repository;

import com.analyticalrx.dataplatform.reportupload.UploadReceipt;
import com.analyticalrx.dataplatform.reportupload.model.ReportDefinition;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

@Repository
public class JdbcReportRowRepository implements ReportRowRepository {

    private final JdbcTemplate jdbc;

    public JdbcReportRowRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public List<String> findReportColumns(
            String schema,
            ReportDefinition definition) {

        return jdbc.queryForList("""
                SELECT column_name
                FROM information_schema.columns
                WHERE table_schema = ?
                  AND table_name = ?
                  AND column_name NOT IN (
                      'upload_id',
                      'source_row_number',
                      'tenant_id',
                      'pharmacy_key'
                  )
                ORDER BY ordinal_position
                """,
                String.class,
                schema,
                definition.tableName());
    }

    @Override
    public int insertRows(
            String schema,
            ReportDefinition definition,
            UploadReceipt receipt,
            List<String> databaseColumns,
            List<List<String>> orderedRows) {

        String sql = buildInsertSql(
                schema,
                definition.tableName(),
                databaseColumns);

        validateRowWidths(databaseColumns, orderedRows);

        int insertedRows = 0;

        for (int i = 0; i < orderedRows.size(); i++) {

            List<String> row = orderedRows.get(i);

            Object[] values =
                    new Object[databaseColumns.size() + 4];

            values[0] = receipt.uploadId();
            values[1] = (long) i + 2;
            values[2] = receipt.tenantId();
            values[3] = receipt.pharmacyKey();

            for (int j = 0; j < row.size(); j++) {
                values[j + 4] = row.get(j);
            }

            int inserted = jdbc.update(sql, values);

            if (inserted != 1) {
                throw new IllegalStateException(
                        "Report row insert failed");
            }

            insertedRows += inserted;
        }

        return insertedRows;
    }

    private String buildInsertSql(
            String schema,
            String tableName,
            List<String> databaseColumns) {

        String columns = databaseColumns.stream()
                .map(this::quoteIdentifier)
                .collect(Collectors.joining(", "));

        String placeholders = String.join(
                ", ",
                Collections.nCopies(
                        databaseColumns.size() + 4, "?"));

        return "INSERT INTO "
                + quoteIdentifier(schema)
                + "."
                + quoteIdentifier(tableName)
                + " (upload_id, source_row_number, tenant_id, "
                + "pharmacy_key, " + columns + ") "
                + "VALUES (" + placeholders + ")";
    }

    private void validateRowWidths(
            List<String> databaseColumns,
            List<List<String>> rows) {

        for (List<String> row : rows) {

            if (row.size() != databaseColumns.size()) {
                throw new IllegalArgumentException(
                        "Mapped row column count mismatch");
            }
        }
    }

    private String quoteIdentifier(String identifier) {

        return "\"" + identifier.replace("\"", "\"\"") + "\"";
    }
}