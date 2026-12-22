package com.analyticalrx.dataplatform.reportupload.service;

import com.analyticalrx.dataplatform.reportupload.model.ParsedReport;
import com.analyticalrx.dataplatform.reportupload.service.ReportParser;
import com.analyticalrx.dataplatform.reportupload.service.ReportParsingService;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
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

        String report =
                "NDC\tDRGNAME\n"
                + "00012345678\tSynthetic Drug\n";

        ParsedReport result = parse(report);

        assertEquals(
                List.of("NDC", "DRGNAME"),
                result.headers());

        assertEquals(1, result.rows().size());

        assertEquals(
                List.of("00012345678", "Synthetic Drug"),
                result.rows().get(0));
    }

    @Test
    void preservesLeadingZeros() throws IOException {

        ParsedReport result = parse(
                "NDC\tDRGNAME\n"
                + "00012345678\tSynthetic Drug\n");

        assertEquals(
                "00012345678",
                result.rows().get(0).get(0));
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
                result.rows().get(0));
    }

    @Test
    void rejectsMissingHeaders() throws IOException {

        assertInvalid("NDC\n00012345678\n");
    }

    @Test
    void rejectsUnexpectedHeaders() throws IOException {

        assertInvalid(
                "NDC\tUNKNOWN\n"
                + "00012345678\tValue\n");
    }

    @Test
    void rejectsDuplicateHeaders() throws IOException {

        assertInvalid(
                "NDC\tNDC\n"
                + "00012345678\t00012345679\n");
    }

    @Test
    void rejectsInconsistentRows() throws IOException {

        assertInvalid(
                "NDC\tDRGNAME\n"
                + "00012345678\tSynthetic Drug\n"
                + "00012345679\n");
    }

    @Test
    void rejectsIncorrectHeaderCase() throws IOException {

        assertInvalid(
                "ndc\tDRGNAME\n"
                + "00012345678\tSynthetic Drug\n");
    }

    @Test
    void supportsQuotedTabSeparatedValues() throws IOException {

        ParsedReport result = parse(
                "NDC\tDRGNAME\n"
                + "00012345678\t\"Synthetic\tDrug\"\n");

        assertEquals(
                "Synthetic\tDrug",
                result.rows().get(0).get(1));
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

        return parser.parse(
                toInputStream(content),
                EXPECTED_HEADERS)
                .orElseThrow();
    }

    private void assertInvalid(String content)
            throws IOException {

        assertTrue(
                parser.parse(
                        toInputStream(content),
                        EXPECTED_HEADERS)
                        .isEmpty());
    }

    private ByteArrayInputStream toInputStream(
            String content) {

        return new ByteArrayInputStream(
                content.getBytes(StandardCharsets.UTF_8));
    }
}