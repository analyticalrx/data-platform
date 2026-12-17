package com.analyticalrx.dataplatform.reportupload.service;

import com.analyticalrx.dataplatform.auth.access.TenantSchemaResolver;
import com.analyticalrx.dataplatform.reportupload.ReportUploadResult;
import com.analyticalrx.dataplatform.reportupload.UploadReceipt;
import com.analyticalrx.dataplatform.reportupload.model.ParsedReport;
import com.analyticalrx.dataplatform.reportupload.model.ReportDefinition;
import com.analyticalrx.dataplatform.reportupload.repository.ReportRowRepository;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Optional;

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

        List<String> databaseColumns = databaseColumns();

        ParsedReport parsed =
                createParsedReport(databaseColumns);

        List<List<String>> expectedRows =
                List.of(databaseColumns.stream()
                        .map(this::valueFor)
                        .toList());

        when(parser.parse(
                report, DEFINITION.expectedHeaders()))
                .thenReturn(Optional.of(parsed));

        when(tenantResolver.findActiveSchemaName(1L))
                .thenReturn(SCHEMA);

        when(repository.findReportColumns(
                SCHEMA, DEFINITION))
                .thenReturn(databaseColumns);

        when(repository.insertRows(
                SCHEMA,
                DEFINITION,
                receipt,
                databaseColumns,
                expectedRows))
                .thenReturn(1);

        ReportUploadResult result =
                service.process(DEFINITION, receipt, report);

        assertEquals(
                new ReportUploadResult.Processed(1),
                result);

        assertEquals(63, databaseColumns.size());

        verify(repository).insertRows(
                SCHEMA,
                DEFINITION,
                receipt,
                databaseColumns,
                expectedRows);
    }

    @Test
    void mapsReorderedHeadersToDatabaseColumns()
            throws IOException {

        List<String> databaseColumns = databaseColumns();

        List<String> reportHeaders =
                databaseColumns.reversed();

        ParsedReport parsed =
                createParsedReport(reportHeaders);

        List<List<String>> expectedRows =
                List.of(databaseColumns.stream()
                        .map(this::valueFor)
                        .toList());

        when(parser.parse(
                report, DEFINITION.expectedHeaders()))
                .thenReturn(Optional.of(parsed));

        when(tenantResolver.findActiveSchemaName(1L))
                .thenReturn(SCHEMA);

        when(repository.findReportColumns(
                SCHEMA, DEFINITION))
                .thenReturn(databaseColumns);

        when(repository.insertRows(
                SCHEMA,
                DEFINITION,
                receipt,
                databaseColumns,
                expectedRows))
                .thenReturn(1);

        ReportUploadResult result =
                service.process(DEFINITION, receipt, report);

        assertEquals(
                new ReportUploadResult.Processed(1),
                result);

        verify(repository).insertRows(
                SCHEMA,
                DEFINITION,
                receipt,
                databaseColumns,
                expectedRows);
    }

    @Test
    void rejectsInvalidLayoutWithoutDatabaseAccess()
            throws IOException {

        when(parser.parse(
                report, DEFINITION.expectedHeaders()))
                .thenReturn(Optional.empty());

        ReportUploadResult result =
                service.process(DEFINITION, receipt, report);

        assertEquals(
                new ReportUploadResult.Rejected(
                        ReportUploadResult.ErrorCode.INVALID_LAYOUT),
                result);

        verifyNoInteractions(
                tenantResolver,
                repository);
    }

    @Test
    void rejectsDatabaseSchemaMismatch()
            throws IOException {

        ParsedReport parsed =
                createParsedReport(databaseColumns());

        when(parser.parse(
                report, DEFINITION.expectedHeaders()))
                .thenReturn(Optional.of(parsed));

        when(tenantResolver.findActiveSchemaName(1L))
                .thenReturn(SCHEMA);

        when(repository.findReportColumns(
                SCHEMA, DEFINITION))
                .thenReturn(List.of("NDC"));

        assertThrows(
                IllegalStateException.class,
                () -> service.process(
                        DEFINITION, receipt, report));

        verify(repository, never()).insertRows(
                anyString(),
                any(),
                any(),
                anyList(),
                anyList());
    }

    @Test
    void propagatesDatabaseWriteFailure()
            throws IOException {

        List<String> databaseColumns = databaseColumns();

        ParsedReport parsed =
                createParsedReport(databaseColumns);

        when(parser.parse(
                report, DEFINITION.expectedHeaders()))
                .thenReturn(Optional.of(parsed));

        when(tenantResolver.findActiveSchemaName(1L))
                .thenReturn(SCHEMA);

        when(repository.findReportColumns(
                SCHEMA, DEFINITION))
                .thenReturn(databaseColumns);

        when(repository.insertRows(
                eq(SCHEMA),
                eq(DEFINITION),
                eq(receipt),
                eq(databaseColumns),
                anyList()))
                .thenThrow(
                        new IllegalStateException(
                                "Database write failed"));

        assertThrows(
                IllegalStateException.class,
                () -> service.process(
                        DEFINITION, receipt, report));
    }

    @Test
    void propagatesInputStreamFailure()
            throws IOException {

        when(parser.parse(
                report, DEFINITION.expectedHeaders()))
                .thenThrow(new IOException("Read failed"));

        assertThrows(
                IOException.class,
                () -> service.process(
                        DEFINITION, receipt, report));

        verifyNoInteractions(
                tenantResolver,
                repository);
    }

    private List<String> databaseColumns() {

        return DEFINITION.databaseColumns()
                .stream()
                .sorted()
                .toList();
    }

    private ParsedReport createParsedReport(
            List<String> headers) {

        List<String> row = headers.stream()
                .map(this::valueFor)
                .toList();

        return new ParsedReport(
                headers,
                List.of(row));
    }

    private String valueFor(String header) {

        return "NDC".equals(header)
                ? "00012345678"
                : "value-" + header;
    }
}