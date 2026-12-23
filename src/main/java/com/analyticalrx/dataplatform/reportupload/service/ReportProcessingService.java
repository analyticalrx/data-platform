package com.analyticalrx.dataplatform.reportupload.service;

import com.analyticalrx.dataplatform.auth.access.TenantSchemaResolver;
import com.analyticalrx.dataplatform.reportupload.ReportUploadResult;
import com.analyticalrx.dataplatform.reportupload.UploadReceipt;
import com.analyticalrx.dataplatform.reportupload.model.ParsedReport;
import com.analyticalrx.dataplatform.reportupload.model.ReportDefinition;
import com.analyticalrx.dataplatform.reportupload.repository.ReportRowRepository;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.io.InputStream;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;

@Service
public class ReportProcessingService {

    private final ReportParser reportParser;
    private final ReportRowRepository reportRowRepository;
    private final TenantSchemaResolver tenantSchemaResolver;

    public ReportProcessingService(
            ReportParser reportParser,
            ReportRowRepository reportRowRepository,
            TenantSchemaResolver tenantSchemaResolver) {

        this.reportParser = reportParser;
        this.reportRowRepository = reportRowRepository;
        this.tenantSchemaResolver = tenantSchemaResolver;
    }

    @Transactional(
        propagation = Propagation.MANDATORY,
        rollbackFor = IOException.class)
public ReportUploadResult process(
        ReportDefinition definition,
        UploadReceipt receipt,
        InputStream report) throws IOException {

    return process(definition, receipt, report, reportParser);
}

@Transactional(
        propagation = Propagation.MANDATORY,
        rollbackFor = IOException.class)
public ReportUploadResult process(
        ReportDefinition definition,
        UploadReceipt receipt,
        InputStream report,
        ReportParser parser) throws IOException {

    Optional<ParsedReport> parsed =
            parser.parse(
                    report,
                    definition.expectedHeaders());

        if (parsed.isEmpty()) {

            return new ReportUploadResult.Rejected(
                    ReportUploadResult.ErrorCode.INVALID_LAYOUT);
        }

        ParsedReport parsedReport = parsed.get();

        String schema = tenantSchemaResolver
                .findActiveSchemaName(receipt.tenantId());

        List<String> databaseColumns =
                reportRowRepository.findReportColumns(
                        schema, definition);

        validateDatabaseColumns(
                databaseColumns, definition);

        List<List<String>> orderedRows = mapRows(
                parsedReport,
                definition,
                databaseColumns);

        int insertedRows = reportRowRepository.insertRows(
                schema,
                definition,
                receipt,
                databaseColumns,
                orderedRows);

        return new ReportUploadResult.Processed(
                insertedRows);
    }

    private void validateDatabaseColumns(
            List<String> databaseColumns,
            ReportDefinition definition) {

        if (databaseColumns.size()
                != definition.databaseColumns().size()

                || !new HashSet<>(databaseColumns)
                        .equals(definition.databaseColumns())) {

            throw new IllegalStateException(
                    "Report database schema mismatch: "
                            + definition.reportType());
        }
    }

    private List<List<String>> mapRows(
            ParsedReport parsedReport,
            ReportDefinition definition,
            List<String> databaseColumns) {

        List<Integer> positions = databaseColumns.stream()
                .map(definition::reportHeaderFor)
                .map(parsedReport.headers()::indexOf)
                .toList();

        if (positions.contains(-1)) {

            throw new IllegalStateException(
                    "Report column mapping mismatch");
        }

        return parsedReport.rows().stream()
                .map(row -> positions.stream()
                        .map(row::get)
                        .toList())
                .toList();
    }
}
