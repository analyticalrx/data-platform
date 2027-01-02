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

    /** Factory used in legacy unit tests where V2 RLS transactions are disabled. */
    public static TenantRlsContext legacyOnly(TenantSchemaResolver legacySchemas) {
        return new TenantRlsContext(null, null, legacySchemas, false);
    }

    /** Returns true when V2 shared-schema + PostgreSQL FORCE ROW LEVEL SECURITY mode is active. */
    public boolean isV2Enabled() {
        return v2Enabled;
    }

    /**
     * Returns the schema name containing canonical operational tables ("app" in V2 mode,
     * or the per-tenant schema in legacy mode).
     */
    public String canonicalSchema(long tenantId) {
        return v2Enabled ? "app" : legacySchemas.findActiveSchemaName(tenantId);
    }

    /**
     * Returns the tenant-specific staging schema used for raw report staging tables
     * (e.g., tenant_analyticalrx_dev.stg_primerx_refills_due).
     */
    public String stagingSchema(long tenantId) {
        return legacySchemas.findActiveSchemaName(tenantId);
    }

    /**
     * Runs the given database operation inside a transaction that sets PostgreSQL's transaction-local
     * session variable app.tenant_id so FORCE ROW LEVEL SECURITY policies expose only that tenant's rows.
     * When the transaction ends, PostgreSQL automatically clears app.tenant_id.
     */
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
