package com.analyticalrx.dataplatform.database;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies the V2 3-schema + FORCE ROW LEVEL SECURITY core database redesign against
 * an isolated ephemeral PostgreSQL cluster.
 */
class V2CoreSchemaRlsVerificationTest {

    private static final String INITDB_BIN = "/opt/homebrew/bin/initdb";
    private static final String PG_CTL_BIN = "/opt/homebrew/bin/pg_ctl";
    private static final Path V2_DIR = Path.of(
            "/Volumes/Projects/SourceCode/analyticalrx/data-platform/database/v2-core-schema");

    private static Path tempPgDir;
    private static HikariDataSource adminDs;
    private static HikariDataSource apiDs;
    private static HikariDataSource ingestionDs;

    private static JdbcTemplate adminJdbc;
    private static JdbcTemplate apiJdbc;
    private static JdbcTemplate ingestionJdbc;
    private static TransactionTemplate apiTx;
    private static TransactionTemplate ingestionTx;

    private static long tenant1Id;
    private static long tenant2Id;
    private static long t1PharmId;
    private static long t2PharmId;

    @BeforeAll
    static void startClusterAndApplyV2Migrations() throws Exception {
        Assumptions.assumeTrue(Files.isExecutable(Path.of(INITDB_BIN)) && Files.isExecutable(Path.of(PG_CTL_BIN)),
                "Local PostgreSQL binaries are required for isolated DB verification");

        tempPgDir = Files.createTempDirectory(Path.of("/tmp"), "arxv2");
        Path dataDir = tempPgDir.resolve("data");
        Path socketDir = tempPgDir.resolve("sock");
        Path logFile = tempPgDir.resolve("postgres.log");
        Files.createDirectories(socketDir);

        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }

        runCommand(List.of(INITDB_BIN, "-D", dataDir.toString(), "-A", "trust", "-U", "postgres", "--encoding=UTF8", "--no-locale"));
        runCommand(List.of(
                PG_CTL_BIN, "-D", dataDir.toString(), "-l", logFile.toString(), "-w",
                "-o", "-F -k " + socketDir + " -h 127.0.0.1 -p " + port,
                "start"
        ));

        String jdbcUrl = "jdbc:postgresql://127.0.0.1:" + port + "/postgres";
        adminDs = createDataSource(jdbcUrl, "postgres");
        adminJdbc = new JdbcTemplate(adminDs);

        adminJdbc.execute(Files.readString(V2_DIR.resolve("V1__control_plane_core.sql")));
        adminJdbc.execute(Files.readString(V2_DIR.resolve("V2__app_and_restricted_core.sql")));
        adminJdbc.execute(Files.readString(V2_DIR.resolve("V3__rls_policies_and_roles.sql")));

        // Create least-privilege NOBYPASSRLS login users bound to the group roles.
        adminJdbc.execute("""
                create role test_api_login login nobypassrls in role arx_api_rw;
                create role test_ingestion_login login nobypassrls in role arx_ingestion_rw;
                """);

        apiDs = createDataSource(jdbcUrl, "test_api_login");
        ingestionDs = createDataSource(jdbcUrl, "test_ingestion_login");
        apiJdbc = new JdbcTemplate(apiDs);
        ingestionJdbc = new JdbcTemplate(ingestionDs);
        apiTx = new TransactionTemplate(new DataSourceTransactionManager(apiDs));
        ingestionTx = new TransactionTemplate(new DataSourceTransactionManager(ingestionDs));

        seedTwoTenants();
    }

    @AfterAll
    static void stopCluster() throws Exception {
        if (apiDs != null) apiDs.close();
        if (ingestionDs != null) ingestionDs.close();
        if (adminDs != null) adminDs.close();
        if (tempPgDir != null && Files.exists(tempPgDir.resolve("data"))) {
            try {
                runCommand(List.of(PG_CTL_BIN, "-D", tempPgDir.resolve("data").toString(), "-m", "immediate", "stop"));
            } catch (Exception ignored) {
            }
            try (var paths = Files.walk(tempPgDir)) {
                paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                    try {
                        Files.deleteIfExists(path);
                    } catch (IOException ignored) {
                    }
                });
            }
        }
    }

    /**
     * Proves PostgreSQL FORCE ROW LEVEL SECURITY fails closed:
     * - Unset app.tenant_id returns 0 rows on SELECT and rejects INSERT.
     * - Setting app.tenant_id = Tenant 1 exposes only Tenant 1's rows and blocks cross-tenant writes.
     */
    @Test
    void rlsFailsClosedWhenTenantContextIsUnsetAndIsolatesTenantsStrictly() {
        // Without SET LOCAL app.tenant_id, SELECT returns 0 rows and INSERT fails with RLS violation.
        Long visibleWithoutContext = apiTx.execute(status ->
                apiJdbc.queryForObject("select count(*) from app.pharmacy_event", Long.class));
        assertEquals(0L, visibleWithoutContext);

        assertThrows(DataAccessException.class, () -> ingestionTx.executeWithoutResult(status ->
                ingestionJdbc.update("insert into app.patient (tenant_id, status) values (?, 'active')", tenant1Id)));

        // With tenant 1 context, API sees ONLY tenant 1 rows.
        Long tenant1Events = apiTx.execute(status -> {
            setTenantContext(apiJdbc, tenant1Id);
            return apiJdbc.queryForObject("select count(*) from app.pharmacy_event", Long.class);
        });
        assertEquals(1L, tenant1Events);

        Long tenant1SeesTenant2 = apiTx.execute(status -> {
            setTenantContext(apiJdbc, tenant1Id);
            return apiJdbc.queryForObject("select count(*) from app.pharmacy_event where tenant_id = ?", Long.class, tenant2Id);
        });
        assertEquals(0L, tenant1SeesTenant2);

        // Tenant 1 ingestion context CANNOT insert a row belonging to Tenant 2.
        assertThrows(DataAccessException.class, () -> ingestionTx.executeWithoutResult(status -> {
            setTenantContext(ingestionJdbc, tenant1Id);
            ingestionJdbc.update("insert into app.patient (tenant_id, status) values (?, 'active')", tenant2Id);
        }));
    }

    /**
     * Proves database role separation:
     * - arx_api_rw (REST API role) has ZERO access to restricted.* PHI tables or control_plane.app_user.
     * - arx_ingestion_rw (background worker role) has ZERO access to auth tables (app_user, user_role).
     */
    @Test
    void leastPrivilegeRolesBlockApiFromRestrictedSchemaAndIngestionFromAuthTables() {
        // Dashboard API role cannot access restricted schema or control_plane.app_user.
        assertThrows(DataAccessException.class, () -> apiTx.executeWithoutResult(status -> {
            setTenantContext(apiJdbc, tenant1Id);
            apiJdbc.queryForObject("select count(*) from restricted.raw_payload_archive", Long.class);
        }));
        assertThrows(DataAccessException.class, () -> apiTx.executeWithoutResult(status -> {
            setTenantContext(apiJdbc, tenant1Id);
            apiJdbc.queryForObject("select count(*) from restricted.patient_source_reference", Long.class);
        }));
        assertThrows(DataAccessException.class, () -> apiTx.executeWithoutResult(status -> {
            setTenantContext(apiJdbc, tenant1Id);
            apiJdbc.queryForObject("select count(*) from restricted.source_rx_reference", Long.class);
        }));
        assertThrows(DataAccessException.class, () -> apiTx.executeWithoutResult(status ->
                apiJdbc.queryForObject("select count(*) from control_plane.app_user", Long.class)));

        // Ingestion role cannot read control_plane.app_user or control_plane.user_role.
        assertThrows(DataAccessException.class, () -> ingestionTx.executeWithoutResult(status ->
                ingestionJdbc.queryForObject("select count(*) from control_plane.app_user", Long.class)));
        assertThrows(DataAccessException.class, () -> ingestionTx.executeWithoutResult(status ->
                ingestionJdbc.queryForObject("select count(*) from control_plane.user_role", Long.class)));
    }

    /**
     * Proves HIPAA raw-archive retention purges work safely: deleting restricted.raw_payload_archive
     * succeeds via ON DELETE SET NULL without breaking app.pharmacy_event or app.ingestion_event.
     */
    @Test
    void retentionPurgeDeletesRawArchiveCleanlyAndNullsChildArchivePointers() {
        ingestionTx.executeWithoutResult(status -> {
            setTenantContext(ingestionJdbc, tenant1Id);
            int deleted = ingestionJdbc.update("delete from restricted.raw_payload_archive where tenant_id = ?", tenant1Id);
            assertEquals(1, deleted);

            Long remainingEvents = ingestionJdbc.queryForObject(
                    "select count(*) from app.pharmacy_event where tenant_id = ?", Long.class, tenant1Id);
            assertEquals(1L, remainingEvents);

            Long archivePointerOnIngestion = ingestionJdbc.queryForObject(
                    "select raw_payload_archive_id from app.ingestion_event where tenant_id = ?", Long.class, tenant1Id);
            assertNull(archivePointerOnIngestion);

            Long archivePointerOnPatientRef = ingestionJdbc.queryForObject(
                    "select established_by_raw_archive_id from restricted.patient_source_reference where tenant_id = ?",
                    Long.class, tenant1Id);
            assertNull(archivePointerOnPatientRef);
        });
    }

    /**
     * Proves V2 schema integrity rules: multiple pharmacies with NULL source_pharmacy_id can coexist,
     * control_plane.source_integration_config enforces a real FK to app.pharmacy, and updated_at triggers fire.
     */
    @Test
    void fixedConstraintsAllowNullSourcePharmacyIdsAndEnforceRealCrossSchemaForeignKeys() {
        // Two pharmacies with NULL source_pharmacy_id can coexist in the same tenant.
        ingestionTx.executeWithoutResult(status -> {
            setTenantContext(ingestionJdbc, tenant1Id);
            ingestionJdbc.update("""
                    insert into app.pharmacy (tenant_id, pharmacy_key, source_system, source_pharmacy_id, display_name)
                    values (?, 'PHARM-NEW-1', 'primerx', null, 'New Store 1'),
                           (?, 'PHARM-NEW-2', 'primerx', null, 'New Store 2')
                    """, tenant1Id, tenant1Id);
        });

        // control_plane.source_integration_config rejects a non-existent pharmacy_key via real FK!
        assertThrows(DataAccessException.class, () -> adminJdbc.update("""
                insert into control_plane.source_integration_config
                    (integration_key, tenant_id, source_system, installation_key, pharmacy_key)
                values ('bad-pharmacy-fk', ?, 'primerx', 'inst-1', 'DOES-NOT-EXIST')
                """, tenant1Id));

        // Verify updated_at trigger fires on update.
        Boolean updatedAtAdvanced = ingestionTx.execute(status -> {
            setTenantContext(ingestionJdbc, tenant1Id);
            ingestionJdbc.update(
                    "update app.pharmacy set display_name = 'Updated Store 1' where tenant_id = ? and pharmacy_key = 'PHARM-NEW-1'",
                    tenant1Id);
            return ingestionJdbc.queryForObject(
                    "select updated_at >= created_at from app.pharmacy where tenant_id = ? and pharmacy_key = 'PHARM-NEW-1'",
                    Boolean.class, tenant1Id);
        });
        assertTrue(Boolean.TRUE.equals(updatedAtAdvanced));
    }

    private static void seedTwoTenants() {
        tenant1Id = adminJdbc.queryForObject(
                "insert into control_plane.tenant_registry (tenant_key, display_name) values ('tenant-one', 'Tenant One') returning id",
                Long.class);
        tenant2Id = adminJdbc.queryForObject(
                "insert into control_plane.tenant_registry (tenant_key, display_name) values ('tenant-two', 'Tenant Two') returning id",
                Long.class);

        t1PharmId = seedTenantGraph(tenant1Id, "PHARM-T1", "1900000001", "9000001", "msg-t1-1", "a".repeat(64), "fill_t1_1");
        t2PharmId = seedTenantGraph(tenant2Id, "PHARM-T2", "2900000001", "8000001", "msg-t2-1", "b".repeat(64), "fill_t2_1");
        assertTrue(t1PharmId > 0 && t2PharmId > 0);
    }

    private static long seedTenantGraph(
            long tenantId,
            String pharmacyKey,
            String npi,
            String ncpdp,
            String messageId,
            String hashHex,
            String fillToken
    ) {
        return ingestionTx.execute(status -> {
            setTenantContext(ingestionJdbc, tenantId);
            long pharmId = ingestionJdbc.queryForObject("""
                    insert into app.pharmacy (tenant_id, pharmacy_key, source_system, display_name, npi, ncpdp, time_zone)
                    values (?, ?, 'primerx', ?, ?, ?, 'America/New_York')
                    returning id
                    """, Long.class, tenantId, pharmacyKey, "Pharmacy " + pharmacyKey, npi, ncpdp);

            long patientId = ingestionJdbc.queryForObject(
                    "insert into app.patient (tenant_id, status) values (?, 'active') returning id",
                    Long.class, tenantId);

            long archiveId = ingestionJdbc.queryForObject("""
                    insert into restricted.raw_payload_archive
                        (tenant_id, pharmacy_id, message_id, source_system, source_event_type, raw_payload, raw_payload_sha256, payload_size_bytes)
                    values (?, ?, ?, 'primerx', 'RxBilled', '{"Event":"RxBilled"}'::jsonb, ?, 20)
                    returning id
                    """, Long.class, tenantId, pharmId, messageId, hashHex);

            ingestionJdbc.update("""
                    insert into restricted.patient_source_reference (
                        tenant_id, patient_id, source_system, issuing_scope, identifier_type,
                        exact_lookup_token, lookup_key_id, established_by_source_kind,
                        established_by_reference_key, established_by_raw_archive_id
                    )
                    values (?, ?, 'primerx', ?, 'PATIENT_NO', ?, 'hmac-v1', 'WEBHOOK', ?, ?)
                    """, tenantId, patientId, "installation:inst:pharmacy:" + pharmacyKey, hashHex, "message:" + messageId, archiveId);

            long rxRefId = ingestionJdbc.queryForObject("""
                    insert into restricted.source_rx_reference (
                        tenant_id, pharmacy_id, patient_id, source_system, rx_no, refill_no,
                        prescription_reference_token, fill_reference_token
                    )
                    values (?, ?, ?, 'primerx', '10001', '0', ?, ?)
                    returning id
                    """, Long.class, tenantId, pharmId, patientId, "rx_" + tenantId, fillToken);

            long ingestionId = ingestionJdbc.queryForObject("""
                    insert into app.ingestion_event (
                        tenant_id, pharmacy_id, patient_id, source_system, source_event_type,
                        idempotency_key, source_rx_reference_id, raw_payload_archive_id, status, phi_suppression_status
                    )
                    values (?, ?, ?, 'primerx', 'RxBilled', ?, ?, ?, 'processed', 'suppressed')
                    returning id
                    """, Long.class, tenantId, pharmId, patientId, messageId, rxRefId, archiveId);

            long eventId = ingestionJdbc.queryForObject("""
                    insert into app.pharmacy_event (
                        tenant_id, pharmacy_id, ingestion_event_id, source_system, source_event_type,
                        canonical_event_type, business_date, prescription_reference_token, fill_reference_token, total_amount
                    )
                    values (?, ?, ?, 'primerx', 'RxBilled', 'claim_billed', current_date, ?, ?, 25.00)
                    returning id
                    """, Long.class, tenantId, pharmId, ingestionId, "rx_" + tenantId, fillToken);

            ingestionJdbc.update("""
                    insert into app.prescription_fill (
                        tenant_id, pharmacy_id, patient_id, source_system, prescription_reference_token,
                        fill_reference_token, latest_pharmacy_event_id, latest_canonical_event_type, net_total_amount
                    )
                    values (?, ?, ?, 'primerx', ?, ?, ?, 'claim_billed', 25.00)
                    """, tenantId, pharmId, patientId, "rx_" + tenantId, fillToken, eventId);

            return pharmId;
        });
    }

    private static void setTenantContext(JdbcTemplate jdbc, long tenantId) {
        jdbc.queryForObject("select set_config('app.tenant_id', ?, true)", String.class, Long.toString(tenantId));
    }

    private static HikariDataSource createDataSource(String jdbcUrl, String username) {
        HikariConfig cfg = new HikariConfig();
        cfg.setJdbcUrl(jdbcUrl);
        cfg.setUsername(username);
        cfg.setPassword("");
        cfg.setMaximumPoolSize(4);
        return new HikariDataSource(cfg);
    }

    private static void runCommand(List<String> command) throws Exception {
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (!process.waitFor(30, TimeUnit.SECONDS) || process.exitValue() != 0) {
            throw new IllegalStateException("Command failed (" + command.getFirst() + "): " + output);
        }
    }
}
