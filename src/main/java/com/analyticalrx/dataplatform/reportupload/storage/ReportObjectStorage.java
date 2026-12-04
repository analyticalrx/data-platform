
package com.analyticalrx.dataplatform.reportupload.storage;

import java.io.IOException;
import java.io.InputStream;

public interface ReportObjectStorage {

    void upload(
            String objectKey,
            InputStream content,
            long contentLength,
            String contentType
    ) throws IOException;
}
