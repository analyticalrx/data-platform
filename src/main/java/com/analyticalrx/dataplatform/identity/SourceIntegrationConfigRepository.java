package com.analyticalrx.dataplatform.identity;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Locale;
import java.util.Optional;

@Repository
public class SourceIntegrationConfigRepository {

    private static final RowMapper<SourceIntegrationConfig> CONFIG_MAPPER = (row, rowNumber) -> new SourceIntegrationConfig(
            row.getLong("id"),
            row.getString("integration_key"),
            row.getLong("tenant_id"),
            row.getString("source_system"),
            row.getString("installation_key"),
            row.getString("pharmacy_key"),
            PatientNumberingScope.valueOf(row.getString("patient_numbering_scope")),
            RefillCycleMapping.valueOf(row.getString("refill_cycle_mapping")),
            row.getBoolean("store_encrypted_patient_id")
    );

    private final JdbcTemplate jdbc;

    public SourceIntegrationConfigRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<SourceIntegrationConfig> findActiveByIntegrationKey(String integrationKey) {
        if (integrationKey == null || integrationKey.isBlank()) {
            return Optional.empty();
        }

        String sql = """
                select id, integration_key, tenant_id, source_system, installation_key, pharmacy_key,
                       patient_numbering_scope, refill_cycle_mapping, store_encrypted_patient_id
                from control_plane.source_integration_config
                where integration_key = ? and status = 'active'
                """;

        return jdbc.query(sql, CONFIG_MAPPER, integrationKey.strip()).stream().findFirst();
    }

    public Optional<SourceIntegrationConfig> findActiveForPharmacy(
            long tenantId,
            String sourceSystem,
            String pharmacyKey
    ) {
        if (tenantId <= 0 || sourceSystem == null || sourceSystem.isBlank()
                || pharmacyKey == null || pharmacyKey.isBlank()) {
            return Optional.empty();
        }

        String normalizedSystem = sourceSystem.strip().toLowerCase(Locale.ROOT);
        String pharmacySpecificSql = """
                select id, integration_key, tenant_id, source_system, installation_key, pharmacy_key,
                       patient_numbering_scope, refill_cycle_mapping, store_encrypted_patient_id
                from control_plane.source_integration_config
                where tenant_id = ? and source_system = ? and pharmacy_key = ? and status = 'active'
                """;

        List<SourceIntegrationConfig> pharmacyMatches = jdbc.query(
                pharmacySpecificSql, CONFIG_MAPPER, tenantId, normalizedSystem, pharmacyKey.strip());
        if (!pharmacyMatches.isEmpty()) {
            return Optional.of(pharmacyMatches.getFirst());
        }

        String installationWideSql = """
                select id, integration_key, tenant_id, source_system, installation_key, pharmacy_key,
                       patient_numbering_scope, refill_cycle_mapping, store_encrypted_patient_id
                from control_plane.source_integration_config
                where tenant_id = ? and source_system = ? and pharmacy_key is null and status = 'active'
                order by id
                """;

        List<SourceIntegrationConfig> installationMatches = jdbc.query(
                installationWideSql, CONFIG_MAPPER, tenantId, normalizedSystem);
        if (installationMatches.size() == 1) {
            return Optional.of(installationMatches.getFirst());
        }

        return Optional.empty();
    }
}
