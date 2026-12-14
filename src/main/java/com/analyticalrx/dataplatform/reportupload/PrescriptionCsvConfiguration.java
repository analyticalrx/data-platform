package com.analyticalrx.dataplatform.reportupload;

import com.analyticalrx.dataplatform.auth.access.TenantSchemaResolver;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "app.report-uploads", name = "prescription-csv-enabled", havingValue = "true")
class PrescriptionCsvConfiguration {

    @Bean
    ReportUploadWorkflow rxsNotPickedUp(JdbcTemplate jdbc, TenantSchemaResolver schemas) {
        return new PrescriptionCsvWorkflow(PrescriptionCsvWorkflow.Layout.RXS_NOT_PICKED_UP, jdbc, schemas);
    }

    @Bean
    ReportUploadWorkflow rxsByPrescriber(JdbcTemplate jdbc, TenantSchemaResolver schemas) {
        return new PrescriptionCsvWorkflow(PrescriptionCsvWorkflow.Layout.RXS_BY_PRESCRIBER, jdbc, schemas);
    }
}
