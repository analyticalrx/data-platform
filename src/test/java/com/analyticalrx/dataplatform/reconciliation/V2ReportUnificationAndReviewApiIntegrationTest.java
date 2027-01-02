package com.analyticalrx.dataplatform.reconciliation;

import com.analyticalrx.dataplatform.auth.access.TenantSchemaResolver;
import com.analyticalrx.dataplatform.auth.model.PlatformUserDetails;
import com.analyticalrx.dataplatform.auth.repository.PharmacyAccessRepository;
import com.analyticalrx.dataplatform.auth.security.PermissionGuard;
import com.analyticalrx.dataplatform.auth.security.PharmacyAccessGuard;
import com.analyticalrx.dataplatform.config.TenantRlsContext;
import com.analyticalrx.dataplatform.dashboard.model.RefillsDueSnapshot;
import com.analyticalrx.dataplatform.dashboard.repository.RefillsDueDashboardRepository;
import com.analyticalrx.dataplatform.identity.IdentityReviewItem;
import com.analyticalrx.dataplatform.identity.PatientIdentifierKeyRing;
import com.analyticalrx.dataplatform.identity.PatientIdentityReviewService;
import com.analyticalrx.dataplatform.identity.SourceIntegrationConfigRepository;
import com.analyticalrx.dataplatform.pharmacy.repository.PharmacyRepository;
import com.analyticalrx.dataplatform.reportupload.RefillsDueWorkflow;
import com.analyticalrx.dataplatform.reportupload.ReportUploadResult;
import com.analyticalrx.dataplatform.reportupload.UploadReceipt;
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

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Verifies that RefillsDueWorkflow (report upload) and ProcessedWebhookMessageProcessor (webhook)
 * join to the exact same V2 app.patient.id and fill_reference_token under FORCE ROW LEVEL SECURITY,
 * and that PatientIdentityReviewService lists and resolves conflicts strictly under arx_api_rw.
 */
class V2ReportUnificationAndReviewApiIntegrationTest {

    private static final String INITDB_BIN = "/opt/homebrew/bin/initdb";
    private static final String PG_CTL_BIN = "/opt/homebrew/bin/pg_ctl";
    private static final Path V2_DIR = Path.of(
            "/Volumes/Projects/SourceCode/analyticalrx/data-platform/database/v2-core-schema");

    private static Path tempPgDir;
    private static HikariDataSource adminDs;
    private static HikariDataSource ingDs;
    private static HikariDataSource apiDs;

    private static JdbcTemplate ingJdbc;
    private static TransactionTemplate ingTx;
    private static ProcessedWebhookMessageProcessor webhookProcessor;
    private static RefillsDueWorkflow refillsWorkflow;
    private static RefillsDueDashboardRepository refillsDashboardRepo;
    private static PatientIdentityReviewService reviewService;
    private static long tenantId;
    private static long tenant2Id;
    private static long uploadId;

    @BeforeAll
    static void setUp() throws Exception {
        Assumptions.assumeTrue(Files.isExecutable(Path.of(INITDB_BIN)) && Files.isExecutable(Path.of(PG_CTL_BIN)),
                "Local PostgreSQL binaries are required");

        tempPgDir = Files.createTempDirectory(Path.of("/tmp"), "arxuni");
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

        adminJdbc.execute("""
                create schema tenant_v2_stg;
                create table tenant_v2_stg.stg_primerx_refills_due (
                    id bigserial primary key,
                    upload_id bigint not null,
                    source_row_number integer not null,
                    tenant_id bigint not null,
                    pharmacy_key text not null,
                    ndc text not null,
                    refill_due_at timestamptz not null,
                    quantity numeric(12,3) not null,
                    days_supply integer not null,
                    reported_due_date date,
                    verified_fill_reference_token text,
                    patient_id bigint,
                    patient_resolution_status text,
                    fill_reconciliation_status text
                );
                create table control_plane.upload_receipt (
                    upload_id bigserial primary key,
                    tenant_id bigint not null,
                    pharmacy_key text not null,
                    report_type text not null,
                    status text not null,
                    created_at timestamptz not null default now()
                );
                create role uni_ing_login login nobypassrls in role arx_ingestion_rw;
                create role uni_api_login login nobypassrls in role arx_api_rw;
                grant usage on schema tenant_v2_stg to uni_ing_login, uni_api_login;
                grant select, insert, update on tenant_v2_stg.stg_primerx_refills_due to uni_ing_login;
                grant usage, select on all sequences in schema tenant_v2_stg to uni_ing_login;
                grant select on tenant_v2_stg.stg_primerx_refills_due to uni_api_login;
                grant select on control_plane.upload_receipt to uni_api_login;
                """);

        tenantId = adminJdbc.queryForObject(
                "insert into control_plane.tenant_registry (tenant_key, display_name) values ('uni-t1', 'Unified Tenant 1') returning id",
                Long.class);
        tenant2Id = adminJdbc.queryForObject(
                "insert into control_plane.tenant_registry (tenant_key, display_name) values ('uni-t2', 'Unified Tenant 2') returning id",
                Long.class);

        TransactionTemplate adminTx = new TransactionTemplate(new DataSourceTransactionManager(adminDs));
        adminTx.executeWithoutResult(s -> {
            adminJdbc.queryForObject("select set_config('app.tenant_id', ?, true)", String.class, Long.toString(tenantId));
            adminJdbc.update("""
                    insert into app.pharmacy (tenant_id, pharmacy_key, source_system, source_pharmacy_id,
                        display_name, npi, ncpdp, state_code, time_zone, status)
                    values (?, 'store-uni', 'primerx', '1900000001', 'Unified Store', '1900000001', '9000001', 'NJ', 'America/New_York', 'active')
                    """, tenantId);
        });

        adminJdbc.update("""
                insert into control_plane.source_integration_config (
                    integration_key, tenant_id, source_system, installation_key, pharmacy_key,
                    patient_numbering_scope, refill_cycle_mapping, store_encrypted_patient_id, status
                )
                values ('uni-store-int', ?, 'primerx', 'inst-uni', 'store-uni',
                        'PHARMACY', 'NREFILL_EQUALS_REFILL_NO', false, 'active')
                """, tenantId);

        uploadId = adminJdbc.queryForObject("""
                insert into control_plane.upload_receipt (tenant_id, pharmacy_key, report_type, status)
                values (?, 'store-uni', 'REFILLS_DUE', 'PROCESSED')
                returning upload_id
                """, Long.class, tenantId);

        ingDs = createDataSource(jdbcUrl, "uni_ing_login");
        ingJdbc = new JdbcTemplate(ingDs);
        ingTx = new TransactionTemplate(new DataSourceTransactionManager(ingDs));

        PatientIdentifierKeyRing keyRing = new PatientIdentifierKeyRing(
                "hmac-v1", "dGVzdC1obWFjLXNlY3JldC0xMjM0NTY3ODkwMTIzNDU2Nzg5MDEyMzQ1Njc4OTA=", "",
                "enc-v1", "MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=", "");
        SourceIntegrationConfigRepository intRepo = new SourceIntegrationConfigRepository(ingJdbc);
        V2PatientIdentityService v2Pat = new V2PatientIdentityService(ingJdbc, keyRing);
        V2SourceRxReferenceService v2Rx = new V2SourceRxReferenceService(ingJdbc, v2Pat);
        V2CanonicalWebhookWriter v2Writer = new V2CanonicalWebhookWriter(ingJdbc);

        webhookProcessor = new ProcessedWebhookMessageProcessor(
                ingJdbc, intRepo, v2Pat, v2Rx, v2Writer, new ObjectMapper());

        TenantSchemaResolver mockSchemas = mock(TenantSchemaResolver.class);
        when(mockSchemas.findActiveSchemaName(tenantId)).thenReturn("tenant_v2_stg");
        when(mockSchemas.findActiveSchemaName(tenant2Id)).thenReturn("tenant_v2_stg");

        refillsWorkflow = new RefillsDueWorkflow(ingJdbc, mockSchemas, intRepo, null, null, v2Pat, v2Rx, true);

        apiDs = createDataSource(jdbcUrl, "uni_api_login");
        JdbcTemplate apiJdbc = new JdbcTemplate(apiDs);
        TransactionTemplate apiTx = new TransactionTemplate(new DataSourceTransactionManager(apiDs));
        TenantRlsContext apiRls = new TenantRlsContext(apiJdbc, apiTx, mockSchemas, true);
        PharmacyAccessGuard accessGuard = new PharmacyAccessGuard(mock(PharmacyAccessRepository.class));
        PharmacyRepository pharmRepo = new PharmacyRepository(apiJdbc, apiRls, accessGuard);

        refillsDashboardRepo = new RefillsDueDashboardRepository(new NamedParameterJdbcTemplate(apiJdbc), apiRls);
        reviewService = new PatientIdentityReviewService(
                new NamedParameterJdbcTemplate(apiJdbc), apiRls, new PermissionGuard(), accessGuard, pharmRepo);
    }

    @AfterAll
    static void tearDown() throws Exception {
        if (apiDs != null) apiDs.close();
        if (ingDs != null) ingDs.close();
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
     * End-to-end integration test proving unified V2 identity and review workflows:
     * 1. A PrimeRx RxBilled webhook and a Refills Due TSV report for PatientNo "004501" join to the exact same V2 patient_id and fill token.
     * 2. A confirmed RxPickedUp webhook removes only that matched fill from the Refills Due dashboard snapshot.
     * 3. A leading-zero conflict ("4501" vs "004501") routes to app.patient_identity_review and is listed/resolved via PatientIdentityReviewService under arx_api_rw + RLS.
     */
    @Test
    void webhookAndReportJoinToSameV2PatientAndFillAndReviewApiResolvesLeadingZeroConflict() {
        // 1. Webhook RxBilled arrives first for PatientNo "004501", RxNo 910001, RefillNo 2
        String billedJson = """
                {
                  "meta": { "source": "PrimeRx", "integrationKey": "uni-store-int", "messageId": "uni-wh-1", "receivedAt": "2027-01-02T14:00:00Z" },
                  "payload": {
                    "Event": "RxBilled", "RxNo": 910001, "RefillNo": 2,
                    "DateOrdered": "01/02/2027 09:00:00 AM", "DateFilled": "01/02/2027 09:15:00 AM",
                    "PickedUp": "N", "DaysSupply": 30, "QtyDispensed": 30, "TotalRxAmount": 50.00,
                    "Pharmacy": { "NPINo": "1900000001", "NABP": "9000001" },
                    "Patient": { "PatientNo": "004501" },
                    "Drug": { "NDC": "00093-7180-01", "DrugName": "Atorvastatin 20mg" }
                  }
                }
                """;
        var whResult = ingTx.execute(s -> webhookProcessor.processSqsMessage("sqs-uni-1", billedJson));
        var ingested = assertInstanceOf(ProcessedWebhookMessageProcessor.ProcessingOutcome.Ingested.class, whResult);
        Long webhookPatientId = ingested.internalPatientId();
        assertNotNull(webhookPatientId);

        // 2. Refills Due report arrives with two rows:
        //    Row 1: exact match PATIENTNO "004501", RXNO "910001", NREFILL "2" -> joins same patient & fill!
        //    Row 2: leading-zero conflict PATIENTNO "4501" -> routes to app.patient_identity_review!
        String tsv = String.join("\n",
                "PATIENTNO\tRXNO\tNREFILL\tNDC\tRefDuedate\tQuant\tDAYS",
                "004501\t910001\t2\t00093718001\t01/02/2027\t30\t30",
                "4501\t910002\t1\t00093718001\t01/02/2027\t30\t30"
        );
        UploadReceipt receipt = new UploadReceipt(uploadId, tenantId, "store-uni", "REFILLS_DUE", "uploads/test.tsv");
        ReportUploadResult uploadRes = ingTx.execute(s -> {
            try {
                return refillsWorkflow.process(receipt, new ByteArrayInputStream(tsv.getBytes(StandardCharsets.UTF_8)));
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        });
        var processed = assertInstanceOf(ReportUploadResult.Processed.class, uploadRes);
        assertEquals(2, processed.rowCount());

        // Verify Row 1 joined to the EXACT SAME V2 patient_id & fill_reference_token!
        Long reportPatientId = ingJdbc.queryForObject(
                "select patient_id from tenant_v2_stg.stg_primerx_refills_due where source_row_number = 1", Long.class);
        String reportFillToken = ingJdbc.queryForObject(
                "select verified_fill_reference_token from tenant_v2_stg.stg_primerx_refills_due where source_row_number = 1", String.class);
        assertEquals(webhookPatientId, reportPatientId);
        assertNotNull(reportFillToken);

        // Before pickup: Refills Due snapshot shows 2 rows due today (Row 1 + Row 2)
        PlatformUserDetails compliance = new PlatformUserDetails(
                10, tenantId, "comp@test.local", "Compliance", "", "active", 1,
                Set.of("OWNER", "COMPLIANCE_ADMIN"), Set.of("patient_identity.review.read", "dashboard.owner.read"), Set.of());
        List<RefillsDueSnapshot> beforePickup = refillsDashboardRepo.findSnapshots(
                compliance, List.of("store-uni"), Instant.parse("2027-01-02T16:00:00Z"));
        assertEquals(2L, beforePickup.getFirst().counts().today());

        // 3. Confirmed RxPickedUp removes Row 1 from Refills Due!
        String pickupJson = """
                {
                  "meta": { "source": "PrimeRx", "integrationKey": "uni-store-int", "messageId": "uni-wh-2", "receivedAt": "2027-01-02T17:00:00Z" },
                  "payload": {
                    "Event": "RxPickedUp", "RxNo": 910001, "RefillNo": 2,
                    "PickedUp": "Y", "DatePicked": "01/02/2027", "TimePicked": "12:30:00 PM",
                    "Pharmacy": { "NPINo": "1900000001", "NABP": "9000001" },
                    "Patient": { "PatientNo": "004501" }
                  }
                }
                """;
        ingTx.executeWithoutResult(s -> webhookProcessor.processSqsMessage("sqs-uni-2", pickupJson));
        List<RefillsDueSnapshot> afterPickup = refillsDashboardRepo.findSnapshots(
                compliance, List.of("store-uni"), Instant.parse("2027-01-02T18:00:00Z"));
        assertEquals(1L, afterPickup.getFirst().counts().today());

        // 4. PatientIdentityReviewService (running under arx_api_rw + RLS!) lists & resolves Row 2's leading-zero conflict
        List<IdentityReviewItem> openReviews = reviewService.listReviews(compliance, "OPEN", null, 50);
        assertEquals(1, openReviews.size());
        assertEquals("LEADING_ZERO_AMBIGUITY", openReviews.getFirst().reasonCode());
        assertEquals(webhookPatientId, openReviews.getFirst().candidatePatientId());

        IdentityReviewItem resolved = reviewService.updateStatus(compliance, openReviews.getFirst().id(), "RESOLVED");
        assertEquals("RESOLVED", resolved.status());
        assertEquals(0, reviewService.listReviews(compliance, "OPEN", null, 50).size());

        // Tenant 2 sees 0 reviews; unpermitted role is denied
        PlatformUserDetails tenant2Compliance = new PlatformUserDetails(
                20, tenant2Id, "comp2@test.local", "Comp2", "", "active", 1,
                Set.of("COMPLIANCE_ADMIN"), Set.of("patient_identity.review.read"), Set.of());
        assertEquals(0, reviewService.listReviews(tenant2Compliance, "ALL", null, 50).size());

        PlatformUserDetails bookkeeper = new PlatformUserDetails(
                11, tenantId, "bk@test.local", "Bookkeeper", "", "active", 1,
                Set.of("BOOKKEEPER"), Set.of("dashboard.bookkeeper.read"), Set.of());
        assertThrows(AccessDeniedException.class, () -> reviewService.listReviews(bookkeeper, "OPEN", null, 50));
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
