package com.analyticalrx.dataplatform.utility;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;

import java.io.IOException;
import java.io.InputStream;

public final class PdfParsingUtils {

    private PdfParsingUtils() {
    }

    public static String extractText(InputStream input)
            throws IOException {

        try (PDDocument document =
                     Loader.loadPDF(input.readAllBytes())) {

            PDFTextStripper stripper = new PDFTextStripper();

            stripper.setSortByPosition(true);

            return stripper.getText(document);
        }
    }
}
