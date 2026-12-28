package com.analyticalrx.dataplatform.reportupload.service;

import com.analyticalrx.dataplatform.auth.access.TenantSchemaResolver;
import com.analyticalrx.dataplatform.reportupload.ReportUploadResult;
import com.analyticalrx.dataplatform.reportupload.UploadReceipt;
import com.analyticalrx.dataplatform.reportupload.exception.ReportFailureClassifier;
import com.analyticalrx.dataplatform.reportupload.exception.ReportFailureClassifier.Code;
import com.analyticalrx.dataplatform.reportupload.exception.ReportFailureClassifier.ContextualFailure;
import com.analyticalrx.dataplatform.reportupload.exception.ReportFailureClassifier.Stage;
import com.analyticalrx.dataplatform.reportupload.model.ParsedReport;
import com.analyticalrx.dataplatform.reportupload.model.ReportDefinition;
import com.analyticalrx.dataplatform.reportupload.repository.ReportRowRepository;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.TreeSet;
import java.util.stream.IntStream;

@Service
public class ReportProcessingService {

    private static final Logger log =
            LoggerFactory.getLogger(ReportProcessingService.class);

    private static final int MAX_LOGGED_VALIDATION_ISSUES = 20;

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

        Stage stage = Stage.REPORT_PARSING;

        try {

            ReportParser.Result result =
                    reportParser.parse(
                            report,
                            definition.expectedHeaders());

            if (result instanceof ReportParser.InvalidLayout invalid) {

                log.warn(
                        "Report rejected: uploadId={}, tenantId={}, "
                        + "reportType={}, stage=REPORT_VALIDATION, "
                        + "errorCode=INVALID_LAYOUT, "
                        + "issueCount={}, issues={}",
                        receipt.uploadId(),
                        receipt.tenantId(),
                        receipt.reportType(),
                        invalid.issues().size(),
                        invalid.issues().stream()
                                .limit(MAX_LOGGED_VALIDATION_ISSUES)
                                .toList());

                return new ReportUploadResult.Rejected(
                        ReportUploadResult.ErrorCode.INVALID_LAYOUT);
            }

            ParsedReport parsedReport =
                    ((ReportParser.Success) result).report();

            stage = Stage.TENANT_RESOLUTION;

            String schema = resolveTenantSchema(receipt);

            stage = Stage.DATABASE_METADATA;

            List<String> databaseColumns =
                    reportRowRepository.findReportColumns(
                            schema,
                            definition);

            stage = Stage.DATABASE_MAPPING;

            validateDatabaseColumns(
                    databaseColumns,
                    definition);

            List<List<String>> orderedRows = mapRows(
                    parsedReport,
                    definition,
                    databaseColumns);

            stage = Stage.REPORT_PERSISTENCE;

            int insertedRows = reportRowRepository.insertRows(
                    schema,
                    definition,
                    receipt,
                    databaseColumns,
                    orderedRows);

            return new ReportUploadResult.Processed(
                    insertedRows);

        } catch (IOException | RuntimeException failure) {

            ReportFailureClassifier.Diagnosis diagnosis =
                    ReportFailureClassifier.describe(
                            failure,
                            stage);

            log.error(
                    "Report processing failed: uploadId={}, "
                    + "tenantId={}, reportType={}, table={}, diagnosis={}",
                    receipt.uploadId(),
                    receipt.tenantId(),
                    receipt.reportType(),
                    definition.tableName(),
                    diagnosis);

            // Preserve the existing transaction rollback
            // and scheduler retry behavior.
            throw failure;
        }
    }

    private String resolveTenantSchema(
            UploadReceipt receipt) {

        try {

            return tenantSchemaResolver.findActiveSchemaName(
                    receipt.tenantId());

        } catch (AccessDeniedException | IllegalStateException failure) {

            throw new ContextualFailure(
                    Code.TENANT_SCHEMA_RESOLUTION_FAILED,
                    Stage.TENANT_RESOLUTION,
                    null,
                    "Unable to resolve schema for tenantId="
                            + receipt.tenantId(),
                    failure);
        }
    }

    private void validateDatabaseColumns(
            List<String> databaseColumns,
            ReportDefinition definition) {

        var missingColumns =
                new TreeSet<>(definition.databaseColumns());

        missingColumns.removeAll(databaseColumns);

        var unexpectedColumns =
                new TreeSet<>(databaseColumns);

        unexpectedColumns.removeAll(
                definition.databaseColumns());

        if (!missingColumns.isEmpty()
                || !unexpectedColumns.isEmpty()
                || databaseColumns.size()
                    != definition.databaseColumns().size()) {

            throw new ContextualFailure(
                    Code.DATABASE_SCHEMA_MISMATCH,
                    Stage.DATABASE_MAPPING,
                    null,
                    "Expected column count="
                            + definition.databaseColumns().size()
                            + ", actual column count="
                            + databaseColumns.size()
                            + ", missing columns="
                            + missingColumns
                            + ", unexpected column count="
                            + unexpectedColumns.size(),
                    null);
        }
    }

    private List<List<String>> mapRows(
            ParsedReport parsedReport,
            ReportDefinition definition,
            List<String> databaseColumns) {

        List<Integer> positions =
                databaseColumns.stream()
                        .map(definition::reportHeaderFor)
                        .map(parsedReport.headers()::indexOf)
                        .toList();

        if (positions.contains(-1)) {

            List<String> unmappedColumns =
                    IntStream.range(0, positions.size())
                            .filter(i -> positions.get(i) == -1)
                            .mapToObj(databaseColumns::get)
                            .toList();

            throw new ContextualFailure(
                    Code.COLUMN_MAPPING_FAILED,
                    Stage.DATABASE_MAPPING,
                    null,
                    "Unmapped database columns="
                            + unmappedColumns,
                    null);
        }

        return parsedReport.rows().stream()
                .map(row -> positions.stream()
                        .map(row::get)
                        .toList())
                .toList();
    }
}