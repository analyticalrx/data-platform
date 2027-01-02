package com.analyticalrx.dataplatform.dashboard;

import com.analyticalrx.dataplatform.auth.access.TenantSchemaResolver;
import com.analyticalrx.dataplatform.auth.model.PlatformUserDetails;
import com.analyticalrx.dataplatform.auth.security.PermissionGuard;
import com.analyticalrx.dataplatform.auth.security.PharmacyAccessGuard;
import com.analyticalrx.dataplatform.config.TenantRlsContext;
import com.analyticalrx.dataplatform.dashboard.model.DashboardResponse;
import com.analyticalrx.dataplatform.dashboard.model.DashboardResponse.TopDrugSummary;
import com.analyticalrx.dataplatform.dashboard.repository.DashboardRepository;
import com.analyticalrx.dataplatform.dashboard.service.DashboardService;
import com.analyticalrx.dataplatform.identity.PatientIdentifierKeyRing;
import com.analyticalrx.dataplatform.identity.SourceIntegrationConfigRepository;
import com.analyticalrx.dataplatform.pharmacy.repository.PharmacyRepository;
import com.analyticalrx.dataplatform.webhook.ProcessedWebhookMessageProcessor;
import com.analyticalrx.dataplatform.webhook.V2CanonicalWebhookWriter;
import com.analyticalrx.dataplatform.webhook.V2PatientIdentityService;
import com.analyticalrx.dataplatform.webhook.V2SourceRxReferenceService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Verifies that V2 Dashboard APIs (owner, pharmacist, finance, top-drugs) read live
 * V2 app.* tables (prescription_fill, pharmacy_event, event_payment, payer, drug)
 * strictly under the least-privilege arx_api_rw role with FORCE ROW LEVEL SECURITY.
 */
class V2DashboardApiIntegrationTest {

    private static final String INITDB_BIN = "/opt/homebrew/bin/initdb";
    private static final String PG_CTL_BIN = "/opt/homebrew/bin/pg_ctl";
    private static final Path V2_DIR = Path.of(
            "/Volumes/Projects/SourceCode/analyticalrx/data-platform/database/v2-core-schema");

    private static Path tempPgDir;
    private static HikariDataSource adminDs;
    private static HikariDataSource apiDs;
    private static HikariDataSource ingestionDs;

    private static DashboardService dashboardService;
    private static long tenant1Id;
    private static long tenant2Id;

    @BeforeAll
    static void setUpClusterAndSeedEvents() throws Exception {
        Assumptions.assumeTrue(Files.isExecutable(Path.of(INITDB_BIN)) && Files.isExecutable(Path.of(PG_CTL_BIN)),
                "Local PostgreSQL binaries are required");

        tempPgDir = Files.createTempDirectory(Path.of("/tmp"), "arxdash");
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
        JdbcTemplate adminJdbc = new JdbcTemplate(adminDs);

        adminJdbc.execute(Files.readString(V2_DIR.resolve("V1__control_plane_core.sql")));
        adminJdbc.execute(Files.readString(V2_DIR.resolve("V2__app_and_restricted_core.sql")));
        adminJdbc.execute(Files.readString(V2_DIR.resolve("V3__rls_policies_and_roles.sql")));

        // Minimal legacy task table in tenant_t1 and tenant_t2 so taskCountsByStore works alongside V2 app.*
        adminJdbc.execute("""
                create schema tenant_t1;
                create table tenant_t1.task (
                    id bigserial primary key, tenant_id bigint not null,
                    pharmacy_key text not null, status text not null, due_at timestamptz
                );
                create schema tenant_t2;
                create table tenant_t2.task (
                    id bigserial primary key, tenant_id bigint not null,
                    pharmacy_key text not null, status text not null, due_at timestamptz
                );
                create role dash_api_login login nobypassrls in role arx_api_rw;
                create role dash_ing_login login nobypassrls in role arx_ingestion_rw;
                grant usage on schema tenant_t1, tenant_t2 to dash_api_login;
                grant select on tenant_t1.task, tenant_t2.task to dash_api_login;
                """);

        tenant1Id = adminJdbc.queryForObject(
                "insert into control_plane.tenant_registry (tenant_key, display_name) values ('tenant-one', 'Tenant One') returning id",
                Long.class);
        tenant2Id = adminJdbc.queryForObject(
                "insert into control_plane.tenant_registry (tenant_key, display_name) values ('tenant-two', 'Tenant Two') returning id",
                Long.class);

        TransactionTemplate adminTx = new TransactionTemplate(new DataSourceTransactionManager(adminDs));
        adminTx.executeWithoutResult(status -> {
            adminJdbc.queryForObject("select set_config('app.tenant_id', ?, true)", String.class, Long.toString(tenant1Id));
            adminJdbc.update("""
                    insert into app.pharmacy (tenant_id, pharmacy_key, source_system, source_pharmacy_id,
                        display_name, npi, ncpdp, state_code, time_zone, status)
                    values (?, 'store-one', 'primerx', '1900000001', 'Store One', '1900000001', '9000001', 'NJ', 'America/New_York', 'active')
                    """, tenant1Id);
        });
        adminTx.executeWithoutResult(status -> {
            adminJdbc.queryForObject("select set_config('app.tenant_id', ?, true)", String.class, Long.toString(tenant2Id));
            adminJdbc.update("""
                    insert into app.pharmacy (tenant_id, pharmacy_key, source_system, source_pharmacy_id,
                        display_name, npi, ncpdp, state_code, time_zone, status)
                    values (?, 'store-two', 'primerx', '1900000002', 'Store Two', '1900000002', '9000002', 'FL', 'America/New_York', 'active')
                    """, tenant2Id);
        });

        adminJdbc.update("""
                insert into control_plane.source_integration_config (
                    integration_key, tenant_id, source_system, installation_key, pharmacy_key,
                    patient_numbering_scope, refill_cycle_mapping, store_encrypted_patient_id, status
                )
                values ('dash-store-one', ?, 'primerx', 'inst-one', 'store-one', 'PHARMACY', 'UNCONFIRMED', false, 'active')
                """, tenant1Id);

        // Ingest 3 webhook events into Tenant 1 as arx_ingestion_rw:
        // Fill 1: RxBilled ($60, ins $45, copay $15) + RxPickedUp (pickedUp=true)
        // Fill 2: RxBilled ($40, cash $40) (not picked up yet)
        ingestionDs = createDataSource(jdbcUrl, "dash_ing_login");
        JdbcTemplate ingJdbc = new JdbcTemplate(ingestionDs);
        TransactionTemplate ingTx = new TransactionTemplate(new DataSourceTransactionManager(ingestionDs));

        PatientIdentifierKeyRing keyRing = new PatientIdentifierKeyRing(
                "hmac-v1", "dGVzdC1obWFjLXNlY3JldC0xMjM0NTY3ODkwMTIzNDU2Nzg5MDEyMzQ1Njc4OTA=", "",
                "enc-v1", "MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=", "");
        V2PatientIdentityService patSvc = new V2PatientIdentityService(ingJdbc, keyRing);
        V2SourceRxReferenceService rxSvc = new V2SourceRxReferenceService(ingJdbc, patSvc);
        V2CanonicalWebhookWriter writer = new V2CanonicalWebhookWriter(ingJdbc);
        ProcessedWebhookMessageProcessor processor = new ProcessedWebhookMessageProcessor(
                ingJdbc, new SourceIntegrationConfigRepository(ingJdbc), patSvc, rxSvc, writer, new ObjectMapper());

        String fill1Billed = """
                {
                  "meta": { "source": "PrimeRx", "integrationKey": "dash-store-one", "messageId": "m1", "receivedAt": "2027-01-01T15:00:00Z" },
                  "payload": {
                    "Event": "RxBilled", "RxNo": 5001, "RefillNo": 1,
                    "DateOrdered": "01/01/2027 09:00:00 AM", "DateFilled": "01/01/2027 09:30:00 AM",
                    "PickedUp": "N", "DaysSupply": 30, "QtyDispensed": 30, "TotalRxAmount": 60.00,
                    "RxPayRecords": [
                      { "InsuranceName": "Acme Health", "BIN": "610011", "PCN": "ACME", "BilledAmount": 60.00, "PaidAmount": 45.00, "PatientPay": 15.00, "CopayPaid": 15.00, "Status": "PAID" }
                    ],
                    "Pharmacy": { "NPINo": "1900000001", "NABP": "9000001" },
                    "Patient": { "PatientNo": "P-1001" },
                    "Drug": { "NDC": "00093-7180-01", "DrugName": "Atorvastatin 20mg" }
                  }
                }
                """;
        String fill1Picked = """
                {
                  "meta": { "source": "PrimeRx", "integrationKey": "dash-store-one", "messageId": "m2", "receivedAt": "2027-01-01T17:00:00Z" },
                  "payload": {
                    "Event": "RxPickedUp", "RxNo": 5001, "RefillNo": 1,
                    "PickedUp": "Y", "DatePicked": "01/01/2027", "TimePicked": "12:00:00 PM",
                    "Pharmacy": { "NPINo": "1900000001", "NABP": "9000001" },
                    "Patient": { "PatientNo": "P-1001" }
                  }
                }
                """;
        String fill2Billed = """
                {
                  "meta": { "source": "PrimeRx", "integrationKey": "dash-store-one", "messageId": "m3", "receivedAt": "2027-01-01T16:00:00Z" },
                  "payload": {
                    "Event": "RxBilled", "RxNo": 5002, "RefillNo": 0,
                    "DateOrdered": "01/01/2027 10:00:00 AM", "DateFilled": "01/01/2027 10:30:00 AM",
                    "PickedUp": "N", "BillType": "CASH", "DaysSupply": 30, "QtyDispensed": 60, "TotalRxAmount": 40.00,
                    "Pharmacy": { "NPINo": "1900000001", "NABP": "9000001" },
                    "Patient": { "PatientNo": "P-1002" },
                    "Drug": { "NDC": "00093-7180-01", "DrugName": "Atorvastatin 20mg" }
                  }
                }
                """;

        for (String msg : List.of(fill1Billed, fill1Picked, fill2Billed)) {
            ingTx.executeWithoutResult(status -> processor.processSqsMessage("sqs-" + msg.hashCode(), msg));
        }

        // Build DashboardService backed strictly by arx_api_rw (NOBYPASSRLS, zero restricted.* access!)
        apiDs = createDataSource(jdbcUrl, "dash_api_login");
        JdbcTemplate apiJdbc = new JdbcTemplate(apiDs);
        TransactionTemplate apiTx = new TransactionTemplate(new DataSourceTransactionManager(apiDs));
        TenantSchemaResolver mockSchemas = mock(TenantSchemaResolver.class);
        when(mockSchemas.findActiveSchemaName(tenant1Id)).thenReturn("tenant_t1");
        when(mockSchemas.findActiveSchemaName(tenant2Id)).thenReturn("tenant_t2");

        TenantRlsContext rlsContext = new TenantRlsContext(apiJdbc, apiTx, mockSchemas, true);
        DashboardRepository dashRepo = new DashboardRepository(new NamedParameterJdbcTemplate(apiJdbc), rlsContext);
        PharmacyRepository pharmRepo = new PharmacyRepository(
                apiJdbc, rlsContext, new PharmacyAccessGuard(mock(com.analyticalrx.dataplatform.auth.repository.PharmacyAccessRepository.class)));
        dashboardService = new DashboardService(dashRepo, pharmRepo, new PermissionGuard(), null);
    }

    @AfterAll
    static void tearDown() throws Exception {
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
     * End-to-end integration test of V2 Dashboard APIs against an isolated PostgreSQL instance:
     * ingests billed/picked-up/cash webhooks as arx_ingestion_rw, then queries Owner, Finance,
     * Pharmacist, and Top Drugs dashboards strictly as arx_api_rw, verifying KPI totals, RBAC denial,
     * and strict multi-tenant RLS isolation (Tenant 2 sees zero rows).
     */
    @Test
    void ownerFinancePharmacistAndTopDrugsDashboardsComputeV2KpisUnderApiRlsRole() {
        LocalDate day = LocalDate.of(2027, 1, 1);
        PlatformUserDetails owner = user(tenant1Id, "OWNER", "dashboard.owner.read");
        DashboardResponse resp = dashboardService.owner(owner, day, day, null);

        assertEquals("AVAILABLE", resp.dataStatus());
        assertEquals(3L, resp.totals().eventCount());
        assertEquals(2L, resp.totals().billedEventCount());
        assertEquals(2L, resp.totals().totalRxCount());
        assertEquals(1L, resp.totals().pickedUpRxCount());
        assertEquals(1L, resp.totals().notPickedUpRxCount());
        assertEquals(2L, resp.totals().uniquePatientCount());
        assertEquals(0, new BigDecimal("100.00").compareTo(resp.totals().totalRevenue()));
        assertEquals(0, new BigDecimal("45.00").compareTo(resp.totals().insurancePaidAmount()));
        assertEquals(0, new BigDecimal("55.00").compareTo(resp.totals().patientCopayAmount()));

        assertEquals(1, resp.topDrugs().size());
        TopDrugSummary topDrug = resp.topDrugs().getFirst();
        assertEquals("Atorvastatin 20mg", topDrug.drugName());
        assertEquals(2L, topDrug.fillCount());
        assertEquals(0, new BigDecimal("100.00").compareTo(topDrug.totalRevenue()));

        assertEquals(2, resp.topPayers().size());
        assertEquals("Acme Health", resp.topPayers().getFirst().payerName());

        // Bookkeeper can open finance dashboard, denied owner/pharmacist
        PlatformUserDetails bookkeeper = user(tenant1Id, "BOOKKEEPER", "dashboard.bookkeeper.read");
        DashboardResponse fin = dashboardService.finance(bookkeeper, day, day, null);
        assertEquals("finance", fin.dashboardId());
        assertEquals(0, fin.topDrugs().size());
        assertThrows(AccessDeniedException.class, () -> dashboardService.owner(bookkeeper, day, day, null));
        assertThrows(AccessDeniedException.class, () -> dashboardService.pharmacist(bookkeeper, day, day, null));

        // Tenant 2 owner sees zero rows from Tenant 1 (FORCE ROW LEVEL SECURITY)
        PlatformUserDetails tenant2Owner = user(tenant2Id, "OWNER", "dashboard.owner.read");
        DashboardResponse t2Resp = dashboardService.owner(tenant2Owner, day, day, null);
        assertEquals("NO_DATA", t2Resp.dataStatus());
        assertEquals(0, t2Resp.topDrugs().size());
        assertEquals(0, t2Resp.topPayers().size());
    }

    private static PlatformUserDetails user(long tenantId, String role, String permission) {
        return new PlatformUserDetails(1, tenantId, "u@test.local", "Test", "", "active", 1,
                Set.of(role), Set.of(permission), Set.of());
    }

    private static HikariDataSource createDataSource(String jdbcUrl, String username) {
        HikariConfig cfg = new HikariConfig();
        cfg.setJdbcUrl(jdbcUrl);
        cfg.setUsername(username);
        cfg.setMaximumPoolSize(4);
        return new HikariDataSource(cfg);
    }

    private static void runCommand(List<String> command) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (!p.waitFor(30, TimeUnit.SECONDS) || p.exitValue() != 0) {
            throw new IllegalStateException("Command failed: " + command + "\n" + out);
        }
    }
}
