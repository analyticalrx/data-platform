package com.analyticalrx.dataplatform.reportupload.validation;

import java.io.IOException;
import java.io.InputStream;
import java.util.Locale;

import org.apache.poi.poifs.filesystem.FileMagic;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;

@Component
public class FileValidator {

    public void validate(MultipartFile file, long maxSize) {

        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("File is required");
        }

        if (file.getSize() > maxSize) {
            throw new IllegalArgumentException(
                    "File exceeds the maximum allowed size");
        }

        String filename = file.getOriginalFilename();

        if (filename == null) {
            throw new IllegalArgumentException("Filename is required");
        }

        filename = filename.toLowerCase(Locale.ROOT);

        boolean xlsx = filename.endsWith(".xlsx");
        boolean xls = filename.endsWith(".xls");

        if (!xlsx && !xls) {
            throw new IllegalArgumentException(
                    "Only .xlsx and .xls files are allowed");
        }

        try (InputStream input =
                     FileMagic.prepareToCheckMagic(file.getInputStream())) {

            FileMagic magic = FileMagic.valueOf(input);

            if ((xlsx && magic != FileMagic.OOXML)
                    || (xls && magic != FileMagic.OLE2)) {

                throw new IllegalArgumentException(
                        "File content does not match the Excel format");
            }

        } catch (IOException ex) {
            throw new IllegalArgumentException(
                    "Unable to validate uploaded file");
        }
    }
}
