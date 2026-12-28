package com.analyticalrx.dataplatform.reportupload.service;

import com.analyticalrx.dataplatform.reportupload.model.ParsedReport;
import com.analyticalrx.dataplatform.reportupload.service.ReportParser.ValidationCode;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class ReportParsingServiceTest {

    private final ReportParser parser =
            new ReportParsingService();

    private static final Set<String> EXPECTED_HEADERS =
            Set.of("NDC", "DRGNAME");

    @Test
    void parsesValidReport() throws IOException {

        ParsedReport result = parse(
                "NDC\tDRGNAME\n"
                + "00012345678\tSynthetic Drug\n");

        assertEquals(
                List.of("NDC", "DRGNAME"),
                result.headers());

        assertEquals(1, result.rows().size());

        assertEquals(
                List.of("00012345678", "Synthetic Drug"),
                result.rows().getFirst());
    }

    @Test
    void preservesLeadingZeros() throws IOException {

        ParsedReport result = parse(
                "NDC\tDRGNAME\n"
                + "00012345678\tSynthetic Drug\n");

        assertEquals(
                "00012345678",
                result.rows().getFirst().getFirst());
    }

    @Test
    void acceptsReorderedHeaders() throws IOException {

        ParsedReport result = parse(
                "DRGNAME\tNDC\n"
                + "Synthetic Drug\t00012345678\n");

        assertEquals(
                List.of("DRGNAME", "NDC"),
                result.headers());

        assertEquals(
                List.of("Synthetic Drug", "00012345678"),
                result.rows().getFirst());
    }

    @Test
    void rejectsMissingHeaders() throws IOException {

        assertIssue(
                "NDC\n00012345678\n",
                ValidationCode.MISSING_HEADER);
    }

    @Test
    void rejectsUnexpectedHeaders() throws IOException {

        assertIssue(
                "NDC\tUNKNOWN\n"
                + "00012345678\tValue\n",
                ValidationCode.UNEXPECTED_HEADER);
    }

    @Test
    void rejectsDuplicateHeaders() throws IOException {

        assertIssue(
                "NDC\tNDC\n"
                + "00012345678\t00012345679\n",
                ValidationCode.DUPLICATE_HEADER);
    }

    @Test
    void rejectsEmptyHeaders() throws IOException {

        assertIssue(
                "NDC\t\n"
                + "00012345678\tValue\n",
                ValidationCode.EMPTY_HEADER);
    }

    @Test
    void rejectsEmptyReports() throws IOException {

        assertIssue(
                "",
                ValidationCode.MISSING_HEADER_ROW);
    }

    @Test
    void rejectsInconsistentRows() throws IOException {

        ReportParser.InvalidLayout result = assertInvalid(
                "NDC\tDRGNAME\n"
                + "00012345678\tSynthetic Drug\n"
                + "00012345679\n");

        assertTrue(result.issues().stream().anyMatch(issue ->
                issue.code() == ValidationCode.INVALID_ROW_WIDTH
                && Long.valueOf(3L).equals(issue.recordNumber())));
    }

    @Test
    void rejectsIncorrectHeaderCase() throws IOException {

        assertIssue(
                "ndc\tDRGNAME\n"
                + "00012345678\tSynthetic Drug\n",
                ValidationCode.UNEXPECTED_HEADER);
    }

    @Test
    void rejectsMalformedTsv() throws IOException {

        assertIssue(
                "NDC\tDRGNAME\n"
                + "00012345678\t\"Unclosed value",
                ValidationCode.MALFORMED_TSV);
    }

    @Test
    void rejectsInvalidEncoding() throws IOException {

        byte[] invalidUtf8 = {
                (byte) 0xC3,
                (byte) 0x28
        };

        ReportParser.InvalidLayout result =
                assertInstanceOf(
                        ReportParser.InvalidLayout.class,
                        parser.parse(
                                new ByteArrayInputStream(invalidUtf8),
                                EXPECTED_HEADERS));

        assertTrue(result.issues().stream().anyMatch(issue ->
                issue.code() == ValidationCode.INVALID_ENCODING));
    }

    @Test
    void excludesUnexpectedHeaderValuesFromDiagnostics()
            throws IOException {

        ReportParser.InvalidLayout result = assertInvalid(
                "NDC\tSENSITIVE_TEST_VALUE\n");

        assertFalse(
                result.issues().toString()
                        .contains("SENSITIVE_TEST_VALUE"));
    }

    @Test
    void propagatesTechnicalInputStreamFailure() {

        IOException cause =
                new IOException("Synthetic read failure");

        InputStream report = new InputStream() {

            @Override
            public int read() throws IOException {
                throw cause;
            }
        };

        IOException failure = assertThrows(
                IOException.class,
                () -> parser.parse(report, EXPECTED_HEADERS));

        assertSame(cause, failure);
    }

    @Test
    void supportsQuotedTabSeparatedValues() throws IOException {

        ParsedReport result = parse(
                "NDC\tDRGNAME\n"
                + "00012345678\t\"Synthetic\tDrug\"\n");

        assertEquals(
                "Synthetic\tDrug",
                result.rows().getFirst().get(1));
    }

    @Test
    void supportsUtf8Bom() throws IOException {

        ParsedReport result = parse(
                "\uFEFFNDC\tDRGNAME\n"
                + "00012345678\tSynthetic Drug\n");

        assertEquals(
                List.of("NDC", "DRGNAME"),
                result.headers());
    }

    private ParsedReport parse(String content)
            throws IOException {

        return assertInstanceOf(
                ReportParser.Success.class,
                parser.parse(
                        toInputStream(content),
                        EXPECTED_HEADERS))
                .report();
    }

    private ReportParser.InvalidLayout assertInvalid(
            String content) throws IOException {

        return assertInstanceOf(
                ReportParser.InvalidLayout.class,
                parser.parse(
                        toInputStream(content),
                        EXPECTED_HEADERS));
    }

    private void assertIssue(
            String content,
            ValidationCode expectedCode) throws IOException {

        ReportParser.InvalidLayout result =
                assertInvalid(content);

        assertTrue(
                result.issues().stream().anyMatch(issue ->
                        issue.code() == expectedCode),
                () -> "Expected validation code: " + expectedCode
                        + ", actual issues: " + result.issues());
    }

    private ByteArrayInputStream toInputStream(
            String content) {

        return new ByteArrayInputStream(
                content.getBytes(StandardCharsets.UTF_8));
    }
}