package com.analyticalrx.dataplatform.reportupload;

import com.analyticalrx.dataplatform.auth.access.TenantSchemaResolver;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
public class RxsByPrescriberWorkflow extends PrescriptionCsvWorkflow {

    public RxsByPrescriberWorkflow(JdbcTemplate jdbc, TenantSchemaResolver schemas) {
        super(Layout.RXS_BY_PRESCRIBER, jdbc, schemas);
    }
}
