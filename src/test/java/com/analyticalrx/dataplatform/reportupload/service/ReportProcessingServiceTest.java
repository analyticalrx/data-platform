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
import com.analyticalrx.dataplatform.reportupload.service.ReportParser.ValidationCode;
import com.analyticalrx.dataplatform.reportupload.service.ReportParser.ValidationIssue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ReportProcessingServiceTest {

    private static final String SCHEMA =
            "tenant_analyticalrx_dev";

    private static final ReportDefinition DEFINITION =
            ReportDefinition.DRUG_DISPENSED;

    private ReportParser parser;
    private ReportRowRepository repository;
    private TenantSchemaResolver tenantResolver;
    private ReportProcessingService service;

    private final UploadReceipt receipt =
            new UploadReceipt(
                    1L,
                    1L,
                    "PHARM-001",
                    "DRUG_DISPENSED",
                    "incoming/synthetic-report.xls");

    private final InputStream report =
            new ByteArrayInputStream(new byte[0]);

    @BeforeEach
    void setUp() {

        parser = mock(ReportParser.class);

        repository = mock(ReportRowRepository.class);

        tenantResolver = mock(TenantSchemaResolver.class);

        service = new ReportProcessingService(
                parser,
                repository,
                tenantResolver);
    }

    @Test
    void processesValidReport() throws IOException {

        List<String> columns = databaseColumns();

        prepareParsedReport(columns);

        prepareDatabaseColumns(columns);

        List<List<String>> expectedRows =
                List.of(columns.stream()
                        .map(this::valueFor)
                        .toList());

        when(repository.insertRows(
                SCHEMA,
                DEFINITION,
                receipt,
                columns,
                expectedRows))
                .thenReturn(1);

        assertEquals(
                new ReportUploadResult.Processed(1),
                service.process(
                        DEFINITION,
                        receipt,
                        report));

        assertEquals(63, columns.size());

        verify(repository).insertRows(
                SCHEMA,
                DEFINITION,
                receipt,
                columns,
                expectedRows);
    }

    @Test
    void mapsReorderedHeadersToDatabaseColumns()
            throws IOException {

        List<String> columns = databaseColumns();

        prepareParsedReport(columns.reversed());

        prepareDatabaseColumns(columns);

        List<List<String>> expectedRows =
                List.of(columns.stream()
                        .map(this::valueFor)
                        .toList());

        when(repository.insertRows(
                SCHEMA,
                DEFINITION,
                receipt,
                columns,
                expectedRows))
                .thenReturn(1);

        assertEquals(
                new ReportUploadResult.Processed(1),
                service.process(
                        DEFINITION,
                        receipt,
                        report));

        verify(repository).insertRows(
                SCHEMA,
                DEFINITION,
                receipt,
                columns,
                expectedRows);
    }

    @Test
    void rejectsInvalidLayoutWithoutDatabaseAccess()
            throws IOException {

        List<ValidationIssue> issues = List.of(
                new ValidationIssue(
                        ValidationCode.MISSING_HEADER,
                        1L,
                        "Required header NDC is missing"));

        when(parser.parse(
                report,
                DEFINITION.expectedHeaders()))
                .thenReturn(
                        new ReportParser.InvalidLayout(issues));

        assertEquals(
                new ReportUploadResult.Rejected(
                        ReportUploadResult.ErrorCode.INVALID_LAYOUT),
                service.process(
                        DEFINITION,
                        receipt,
                        report));

        verifyNoInteractions(
                tenantResolver,
                repository);
    }

    @Test
    void classifiesDatabaseSchemaMismatch()
            throws IOException {

        prepareParsedReport(databaseColumns());

        prepareDatabaseColumns(List.of("NDC"));

        ContextualFailure failure = assertThrows(
                ContextualFailure.class,
                () -> service.process(
                        DEFINITION,
                        receipt,
                        report));

        var diagnosis = ReportFailureClassifier.describe(
                failure,
                Stage.DATABASE_MAPPING);

        assertEquals(
                Code.DATABASE_SCHEMA_MISMATCH,
                diagnosis.code());

        assertEquals(
                Stage.DATABASE_MAPPING,
                diagnosis.stage());

        verify(repository, never()).insertRows(
                anyString(),
                any(),
                any(),
                anyList(),
                anyList());
    }

    @Test
    void classifiesTenantResolutionFailure()
            throws IOException {

        prepareParsedReport(databaseColumns());

        AccessDeniedException cause =
                new AccessDeniedException(
                        "Synthetic tenant access failure");

        when(tenantResolver.findActiveSchemaName(1L))
                .thenThrow(cause);

        ContextualFailure failure = assertThrows(
                ContextualFailure.class,
                () -> service.process(
                        DEFINITION,
                        receipt,
                        report));

        var diagnosis = ReportFailureClassifier.describe(
                failure,
                Stage.TENANT_RESOLUTION);

        assertEquals(
                Code.TENANT_SCHEMA_RESOLUTION_FAILED,
                diagnosis.code());

        assertEquals(
                Stage.TENANT_RESOLUTION,
                diagnosis.stage());

        assertSame(cause, failure.getCause());

        verifyNoInteractions(repository);
    }

    @Test
    void propagatesDatabaseWriteFailure()
            throws IOException {

        List<String> columns = databaseColumns();

        prepareParsedReport(columns);

        prepareDatabaseColumns(columns);

        IllegalStateException cause =
                new IllegalStateException(
                        "Synthetic database failure");

        when(repository.insertRows(
                eq(SCHEMA),
                eq(DEFINITION),
                eq(receipt),
                eq(columns),
                anyList()))
                .thenThrow(cause);

        IllegalStateException failure = assertThrows(
                IllegalStateException.class,
                () -> service.process(
                        DEFINITION,
                        receipt,
                        report));

        assertSame(cause, failure);
    }

    @Test
    void propagatesInputStreamFailure()
            throws IOException {

        IOException cause =
                new IOException("Synthetic read failure");

        when(parser.parse(
                report,
                DEFINITION.expectedHeaders()))
                .thenThrow(cause);

        IOException failure = assertThrows(
                IOException.class,
                () -> service.process(
                        DEFINITION,
                        receipt,
                        report));

        assertSame(cause, failure);

        assertEquals(
                Code.REPORT_STREAM_FAILED,
                ReportFailureClassifier.classify(failure));

        verifyNoInteractions(
                tenantResolver,
                repository);
    }

    @Test
    void excludesRawExceptionMessagesFromDiagnosis() {

        RuntimeException failure =
                new RuntimeException("SENSITIVE_TEST_VALUE");

        var diagnosis = ReportFailureClassifier.describe(
                failure,
                Stage.REPORT_PARSING);

        assertEquals(
                Code.UNEXPECTED_ERROR,
                diagnosis.code());

        assertFalse(
                diagnosis.toString()
                        .contains("SENSITIVE_TEST_VALUE"));
    }

    private void prepareParsedReport(
            List<String> headers) throws IOException {

        List<String> row = headers.stream()
                .map(this::valueFor)
                .toList();

        ParsedReport parsed = new ParsedReport(
                headers,
                List.of(row));

        when(parser.parse(
                report,
                DEFINITION.expectedHeaders()))
                .thenReturn(
                        new ReportParser.Success(parsed));
    }

    private void prepareDatabaseColumns(
            List<String> columns) {

        when(tenantResolver.findActiveSchemaName(1L))
                .thenReturn(SCHEMA);

        when(repository.findReportColumns(
                SCHEMA,
                DEFINITION))
                .thenReturn(columns);
    }

    private List<String> databaseColumns() {

        return DEFINITION.databaseColumns()
                .stream()
                .sorted()
                .toList();
    }

    private String valueFor(String header) {

        return "NDC".equals(header)
                ? "00012345678"
                : "value-" + header;
    }
}