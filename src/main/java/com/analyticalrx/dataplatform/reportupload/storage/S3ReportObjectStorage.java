
package com.analyticalrx.dataplatform.reportupload.storage;

import java.io.IOException;
import java.io.InputStream;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;

@Component
public class S3ReportObjectStorage implements ReportObjectStorage {

    private final S3Client s3Client;
    private final String bucketName;

    public S3ReportObjectStorage(
            S3Client s3Client,
            @Value("${app.report-uploads.bucket}") String bucketName) {

        this.s3Client = s3Client;
        this.bucketName = bucketName;
    }

    @Override
    public void upload(
            String objectKey,
            InputStream content,
            long contentLength,
            String contentType) throws IOException {

        PutObjectRequest request = PutObjectRequest.builder()
                .bucket(bucketName)
                .key(objectKey)
                .contentType(contentType)
                .build();

        s3Client.putObject(
                request,
                RequestBody.fromInputStream(content, contentLength)
        );
    }
}
