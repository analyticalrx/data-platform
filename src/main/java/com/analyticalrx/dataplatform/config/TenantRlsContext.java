package com.analyticalrx.dataplatform.config;

import com.analyticalrx.dataplatform.auth.access.TenantSchemaResolver;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.function.Supplier;

/**
 * Centralizes V2 schema resolution ("app" vs legacy tenant schema) and transaction-local
 * PostgreSQL Row-Level Security context (SELECT set_config('app.tenant_id', ?, true)).
 */
@Component
public class TenantRlsContext {

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final TenantSchemaResolver legacySchemas;
    private final boolean v2Enabled;

    public TenantRlsContext(
            JdbcTemplate jdbc,
            TransactionTemplate transaction,
            TenantSchemaResolver legacySchemas,
            @Value("${app.schema.v2-enabled:true}") boolean v2Enabled
    ) {
        this.jdbc = jdbc;
        this.transaction = transaction;
        this.legacySchemas = legacySchemas;
        this.v2Enabled = v2Enabled;
    }

    public static TenantRlsContext legacyOnly(TenantSchemaResolver legacySchemas) {
        return new TenantRlsContext(null, null, legacySchemas, false);
    }

    public boolean isV2Enabled() {
        return v2Enabled;
    }

    public String canonicalSchema(long tenantId) {
        return v2Enabled ? "app" : legacySchemas.findActiveSchemaName(tenantId);
    }

    public String stagingSchema(long tenantId) {
        return legacySchemas.findActiveSchemaName(tenantId);
    }

    public <T> T executeInTenant(long tenantId, Supplier<T> action) {
        if (!v2Enabled || transaction == null || jdbc == null) {
            return action.get();
        }
        return transaction.execute(status -> {
            jdbc.queryForObject(
                    "select set_config('app.tenant_id', ?, true)",
                    String.class,
                    Long.toString(tenantId)
            );
            return action.get();
        });
    }
}
