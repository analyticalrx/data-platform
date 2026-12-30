package com.analyticalrx.dataplatform.reportupload;

import com.analyticalrx.dataplatform.auth.access.TenantSchemaResolver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.OffsetDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class RefillsDueWorkflowTest {

    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final TenantSchemaResolver tenantSchemas = mock(TenantSchemaResolver.class);
    private final RefillsDueWorkflow workflow = new RefillsDueWorkflow(jdbc, tenantSchemas);
    private final UploadReceipt receipt = new UploadReceipt(12L, 34L, "test-pharmacy", "REFILLS_DUE", "test.xls");

    @ParameterizedTest
    @CsvSource({
            "10/31/2024, 2024-10-31T00:00Z, 2024-10-31",
            "2024-10-31T08:15:00-04:00, 2024-10-31T08:15-04:00, "
    })
    void storesTheDueDateWithTheApprovedFields(
            String exportValue, String expectedTimestamp, LocalDate expectedReportedDate) throws IOException {
        when(tenantSchemas.findActiveSchemaName(34L)).thenReturn("tenant_test");
        OffsetDateTime expectedDueAt = OffsetDateTime.parse(expectedTimestamp);
        when(jdbc.update(contains("insert into tenant_test.stg_primerx_refills_due"), eq(12L), eq(1L),
                eq(34L), eq("test-pharmacy"), eq("01234567890"), eq(expectedDueAt), eq(new BigDecimal("30")), eq(30),
                eq(expectedReportedDate)))
                .thenReturn(1);

        ReportUploadResult result = workflow.process(receipt, report("""
                PATIENTNO\tNDC\tQuant\tDAYS\tRefDuedate
                SYNTHETIC-PATIENT\t01234567890\t30\t30\t%s
                """.formatted(exportValue)));

        assertEquals(new ReportUploadResult.Processed(1), result);
        verify(jdbc).update(contains("insert into tenant_test.stg_primerx_refills_due"), eq(12L), eq(1L),
                eq(34L), eq("test-pharmacy"), eq("01234567890"), eq(expectedDueAt), eq(new BigDecimal("30")), eq(30),
                eq(expectedReportedDate));
    }

    @Test
    void rejectsAnImpossibleDateBeforeWritingAnyRows() throws IOException {
        ReportUploadResult result = workflow.process(receipt, report("""
                NDC\tQuant\tDAYS\tRefDuedate
                01234567890\t30\t30\t2024-10-31T08:15:00-04:00
                01234567890\t30\t30\t02/30/2025
                """));

        assertEquals(new ReportUploadResult.Rejected(ReportUploadResult.ErrorCode.INVALID_REPORT_DATA), result);
        verifyNoInteractions(jdbc, tenantSchemas);
    }

    @Test
    void rejectsAMissingDueDateHeaderBeforeWritingAnyRows() throws IOException {
        ReportUploadResult result = workflow.process(receipt, report("""
                NDC\tQuant\tDAYS\tDuedate
                01234567890\t30\t30\t10/31/2024
                """));

        assertEquals(new ReportUploadResult.Rejected(ReportUploadResult.ErrorCode.INVALID_LAYOUT), result);
        verifyNoInteractions(jdbc, tenantSchemas);
    }

    private ByteArrayInputStream report(String text) {
        return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
    }
}
