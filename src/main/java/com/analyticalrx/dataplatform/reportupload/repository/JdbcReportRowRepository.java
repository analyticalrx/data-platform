package com.analyticalrx.dataplatform.reportupload.repository;

import com.analyticalrx.dataplatform.reportupload.UploadReceipt;
import com.analyticalrx.dataplatform.reportupload.exception.ReportFailureClassifier;
import com.analyticalrx.dataplatform.reportupload.exception.ReportFailureClassifier.Code;
import com.analyticalrx.dataplatform.reportupload.exception.ReportFailureClassifier.ContextualFailure;
import com.analyticalrx.dataplatform.reportupload.exception.ReportFailureClassifier.Stage;
import com.analyticalrx.dataplatform.reportupload.model.ReportDefinition;

import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

@Repository
public class JdbcReportRowRepository
        implements ReportRowRepository {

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

        validateRowWidths(databaseColumns, orderedRows);

        String sql = buildInsertSql(
                schema,
                definition.tableName(),
                databaseColumns);

        int insertedRows = 0;

        for (int i = 0; i < orderedRows.size(); i++) {

            long recordNumber = (long) i + 2;

            List<String> row = orderedRows.get(i);

            Object[] values =
                    new Object[databaseColumns.size() + 4];

            values[0] = receipt.uploadId();
            values[1] = recordNumber;
            values[2] = receipt.tenantId();
            values[3] = receipt.pharmacyKey();

            for (int j = 0; j < row.size(); j++) {
                values[j + 4] = row.get(j);
            }

            int inserted;

            try {

                inserted = jdbc.update(sql, values);

            } catch (DataAccessException failure) {

                throw new ContextualFailure(
                        ReportFailureClassifier.classify(failure),
                        Stage.REPORT_PERSISTENCE,
                        recordNumber,
                        "Insert failed for table "
                                + schema + "." + definition.tableName(),
                        failure);
            }

            if (inserted != 1) {

                throw new ContextualFailure(
                        Code.ROW_COUNT_MISMATCH,
                        Stage.REPORT_PERSISTENCE,
                        recordNumber,
                        "Expected 1 inserted row but received "
                                + inserted,
                        null);
            }

            insertedRows += inserted;
        }

        return insertedRows;
    }

    private void validateRowWidths(
            List<String> databaseColumns,
            List<List<String>> rows) {

        for (int i = 0; i < rows.size(); i++) {

            List<String> row = rows.get(i);

            if (row.size() != databaseColumns.size()) {

                throw new ContextualFailure(
                        Code.MAPPED_ROW_WIDTH_MISMATCH,
                        Stage.DATABASE_MAPPING,
                        (long) i + 2,
                        "Expected " + databaseColumns.size()
                                + " mapped columns but received "
                                + row.size(),
                        null);
            }
        }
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
                        databaseColumns.size() + 4,
                        "?"));

        return "INSERT INTO "
                + quoteIdentifier(schema)
                + "."
                + quoteIdentifier(tableName)
                + " (upload_id, source_row_number, tenant_id, "
                + "pharmacy_key, " + columns + ") "
                + "VALUES (" + placeholders + ")";
    }

    private String quoteIdentifier(String identifier) {

        return "\"" + identifier.replace("\"", "\"\"") + "\"";
    }
}