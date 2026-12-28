package com.analyticalrx.dataplatform.reportupload.repository;

import com.analyticalrx.dataplatform.reportupload.UploadReceipt;
import com.analyticalrx.dataplatform.reportupload.exception.ReportFailureClassifier;
import com.analyticalrx.dataplatform.reportupload.exception.ReportFailureClassifier.Code;
import com.analyticalrx.dataplatform.reportupload.exception.ReportFailureClassifier.ContextualFailure;
import com.analyticalrx.dataplatform.reportupload.exception.ReportFailureClassifier.Stage;
import com.analyticalrx.dataplatform.reportupload.model.ReportDefinition;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.SQLException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class JdbcReportRowRepositoryTest {

    private static final String SCHEMA =
            "tenant_analyticalrx_dev";

    private static final ReportDefinition DEFINITION =
            ReportDefinition.DRUG_DISPENSED;

    private JdbcTemplate jdbc;
    private JdbcReportRowRepository repository;

    private final UploadReceipt receipt =
            new UploadReceipt(
                    1L,
                    1L,
                    "PHARM-001",
                    "DRUG_DISPENSED",
                    "incoming/synthetic-report.xls");

    @BeforeEach
    void setUp() {

        jdbc = mock(JdbcTemplate.class);

        repository = new JdbcReportRowRepository(jdbc);
    }

    @Test
    void retrievesActualDatabaseColumns() {

        List<String> columns =
                List.of("DRGNAME", "NDC", "QUANT");

        when(jdbc.queryForList(
                anyString(),
                eq(String.class),
                eq(SCHEMA),
                eq(DEFINITION.tableName())))
                .thenReturn(columns);

        assertEquals(
                columns,
                repository.findReportColumns(
                        SCHEMA,
                        DEFINITION));

        verify(jdbc).queryForList(
                contains("ORDER BY ordinal_position"),
                eq(String.class),
                eq(SCHEMA),
                eq(DEFINITION.tableName()));
    }

    @Test
    void insertsRowsUsingActualDatabaseColumnOrder() {

        List<String> columns =
                List.of("DRGNAME", "NDC", "QUANT");

        List<List<String>> rows = List.of(
                List.of("Synthetic Drug A", "00012345678", "30"),
                List.of("Synthetic Drug B", "00012345679", "45"));

        when(jdbc.update(
                anyString(),
                any(Object[].class)))
                .thenReturn(1);

        assertEquals(
                2,
                repository.insertRows(
                        SCHEMA,
                        DEFINITION,
                        receipt,
                        columns,
                        rows));

        ArgumentCaptor<String> sqlCaptor =
                ArgumentCaptor.forClass(String.class);

        ArgumentCaptor<Object[]> valuesCaptor =
                ArgumentCaptor.forClass(Object[].class);

        verify(jdbc, times(2)).update(
                sqlCaptor.capture(),
                valuesCaptor.capture());

        assertEquals(
                "INSERT INTO \"tenant_analyticalrx_dev\"."
                + "\"stg_primerx_drug_dispensed\" "
                + "(upload_id, source_row_number, tenant_id, "
                + "pharmacy_key, \"DRGNAME\", \"NDC\", \"QUANT\") "
                + "VALUES (?, ?, ?, ?, ?, ?, ?)",
                sqlCaptor.getValue());

        assertArrayEquals(
                new Object[]{
                        1L,
                        2L,
                        1L,
                        "PHARM-001",
                        "Synthetic Drug A",
                        "00012345678",
                        "30"
                },
                valuesCaptor.getAllValues().get(0));

        assertArrayEquals(
                new Object[]{
                        1L,
                        3L,
                        1L,
                        "PHARM-001",
                        "Synthetic Drug B",
                        "00012345679",
                        "45"
                },
                valuesCaptor.getAllValues().get(1));
    }

    @Test
    void rejectsIncorrectMappedRowWidth() {

        List<String> columns =
                List.of("NDC", "DRGNAME");

        List<List<String>> rows = List.of(
                List.of("00012345678", "Synthetic Drug"),
                List.of("00012345679"));

        ContextualFailure failure = assertThrows(
                ContextualFailure.class,
                () -> repository.insertRows(
                        SCHEMA,
                        DEFINITION,
                        receipt,
                        columns,
                        rows));

        var diagnosis = ReportFailureClassifier.describe(
                failure,
                Stage.REPORT_PERSISTENCE);

        assertEquals(
                Code.MAPPED_ROW_WIDTH_MISMATCH,
                diagnosis.code());

        assertEquals(
                Long.valueOf(3L),
                diagnosis.recordNumber());

        assertEquals(
                Stage.DATABASE_MAPPING,
                diagnosis.stage());

        verifyNoInteractions(jdbc);
    }

    @Test
    void detectsUnexpectedInsertedRowCount() {

        List<String> columns =
                List.of("NDC", "DRGNAME");

        List<List<String>> rows = List.of(
                List.of("00012345678", "Synthetic Drug"));

        when(jdbc.update(
                anyString(),
                any(Object[].class)))
                .thenReturn(0);

        ContextualFailure failure = assertThrows(
                ContextualFailure.class,
                () -> repository.insertRows(
                        SCHEMA,
                        DEFINITION,
                        receipt,
                        columns,
                        rows));

        assertEquals(
                Code.ROW_COUNT_MISMATCH,
                ReportFailureClassifier.classify(failure));
    }

    @Test
    void classifiesDuplicateKeyWithRecordNumber() {

        List<String> columns =
                List.of("NDC", "DRGNAME");

        List<List<String>> rows = List.of(
                List.of("00012345678", "Synthetic Drug A"),
                List.of("00012345679", "Synthetic Drug B"));

        SQLException sqlCause =
                new SQLException(
                        "Synthetic duplicate key",
                        "23505");

        DuplicateKeyException cause =
                new DuplicateKeyException(
                        "Synthetic database failure",
                        sqlCause);

        when(jdbc.update(
                anyString(),
                any(Object[].class)))
                .thenReturn(1)
                .thenThrow(cause);

        ContextualFailure failure = assertThrows(
                ContextualFailure.class,
                () -> repository.insertRows(
                        SCHEMA,
                        DEFINITION,
                        receipt,
                        columns,
                        rows));

        var diagnosis = ReportFailureClassifier.describe(
                failure,
                Stage.REPORT_PERSISTENCE);

        assertEquals(
                Code.DATABASE_DUPLICATE_KEY,
                diagnosis.code());

        assertEquals(
                "23505",
                diagnosis.sqlState());

        assertEquals(
                Long.valueOf(3L),
                diagnosis.recordNumber());

        assertEquals(
                Stage.REPORT_PERSISTENCE,
                diagnosis.stage());

        assertSame(cause, failure.getCause());
    }

    @ParameterizedTest
    @CsvSource({
            "23505, DATABASE_DUPLICATE_KEY",
            "23502, DATABASE_CONSTRAINT_VIOLATION",
            "23503, DATABASE_CONSTRAINT_VIOLATION",
            "23514, DATABASE_CONSTRAINT_VIOLATION",
            "22001, DATABASE_INVALID_DATA",
            "42P01, DATABASE_SCHEMA_MISMATCH",
            "42703, DATABASE_SCHEMA_MISMATCH",
            "42501, DATABASE_ACCESS_DENIED",
            "40P01, DATABASE_DEADLOCK",
            "40001, DATABASE_SERIALIZATION_FAILURE",
            "08006, DATABASE_CONNECTION_FAILED",
            "55P03, DATABASE_LOCK_FAILED",
            "57014, DATABASE_QUERY_CANCELLED",
            "53100, DATABASE_RESOURCE_FAILED"
    })
    void classifiesPostgresSqlState(
            String sqlState,
            Code expectedCode) {

        SQLException failure =
                new SQLException(
                        "Synthetic database failure",
                        sqlState);

        assertEquals(
                expectedCode,
                ReportFailureClassifier.classify(failure));
    }
}