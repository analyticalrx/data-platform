package com.analyticalrx.dataplatform.reportupload;

import com.analyticalrx.dataplatform.auth.access.TenantSchemaResolver;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
public class RxsNotPickedUpWorkflow extends PrescriptionCsvWorkflow {

    public RxsNotPickedUpWorkflow(JdbcTemplate jdbc, TenantSchemaResolver schemas) {
        super(Layout.RXS_NOT_PICKED_UP, jdbc, schemas);
    }
}
