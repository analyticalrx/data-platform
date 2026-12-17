package com.analyticalrx.dataplatform.reportupload.repository;

import com.analyticalrx.dataplatform.reportupload.UploadReceipt;
import com.analyticalrx.dataplatform.reportupload.model.ReportDefinition;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;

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

        List<String> result =
                repository.findReportColumns(
                        SCHEMA, DEFINITION);

        assertEquals(columns, result);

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
                List.of("Synthetic Drug B", "00012345679", "45")
        );

        when(jdbc.update(
                anyString(),
                any(Object[].class)))
                .thenReturn(1);

        int inserted = repository.insertRows(
                SCHEMA,
                DEFINITION,
                receipt,
                columns,
                rows);

        assertEquals(2, inserted);

        ArgumentCaptor<String> sqlCaptor =
                ArgumentCaptor.forClass(String.class);

        ArgumentCaptor<Object[]> valuesCaptor =
                ArgumentCaptor.forClass(Object[].class);

        verify(jdbc, times(2)).update(
                sqlCaptor.capture(),
                valuesCaptor.capture());

        String sql = sqlCaptor.getValue();

        assertEquals(
                "INSERT INTO \"tenant_analyticalrx_dev\"."
                + "\"stg_primerx_drug_dispensed\" "
                + "(upload_id, source_row_number, tenant_id, "
                + "pharmacy_key, \"DRGNAME\", \"NDC\", \"QUANT\") "
                + "VALUES (?, ?, ?, ?, ?, ?, ?)",
                sql);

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
                List.of("00012345679")
        );

        assertThrows(
                IllegalArgumentException.class,
                () -> repository.insertRows(
                        SCHEMA,
                        DEFINITION,
                        receipt,
                        columns,
                        rows));

        verifyNoInteractions(jdbc);
    }

    @Test
    void throwsExceptionWhenInsertDoesNotSaveRow() {

        List<String> columns =
                List.of("NDC", "DRGNAME");

        List<List<String>> rows = List.of(
                List.of("00012345678", "Synthetic Drug")
        );

        when(jdbc.update(
                anyString(),
                any(Object[].class)))
                .thenReturn(0);

        assertThrows(
                IllegalStateException.class,
                () -> repository.insertRows(
                        SCHEMA,
                        DEFINITION,
                        receipt,
                        columns,
                        rows));
    }
}