

package com.analyticalrx.dataplatform.reportupload.validation;

import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;

@Component
public class FileValidator {

    private final Set<String> allowedExtensions;

    public FileValidator(
            @Value("${app.report-uploads.allowed-extensions:xlsx,xls,csv,pdf}")
            String configuredExtensions) {

        this.allowedExtensions = Arrays.stream(
                        configuredExtensions.split(","))
                .map(String::trim)
                .map(value -> value.toLowerCase(Locale.ROOT))
                .filter(value -> !value.isBlank())
                .collect(Collectors.toUnmodifiableSet());
    }

    public void validate(MultipartFile file, long maxSize) {

        // Validate that a file was provided.
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException(
                    "File is required");
        }

        // Validate maximum file size.
        if (file.getSize() > maxSize) {
            throw new IllegalArgumentException(
                    "File exceeds the maximum allowed size");
        }

        // Validate filename.
        String filename = file.getOriginalFilename();

        if (filename == null || filename.isBlank()) {
            throw new IllegalArgumentException(
                    "Filename is required");
        }

        filename = filename.toLowerCase(Locale.ROOT);

        // Extract the file extension.
        int dotIndex = filename.lastIndexOf('.');

        String extension = dotIndex >= 0
                ? filename.substring(dotIndex + 1)
                : "";

        // Validate against configurable supported formats.
        if (!allowedExtensions.contains(extension)) {
            throw new IllegalArgumentException(
                    "Unsupported file format. Allowed extensions: "
                    + String.join(", ", allowedExtensions));
        }
    }
}
