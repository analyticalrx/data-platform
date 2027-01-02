package com.analyticalrx.dataplatform.reconciliation;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.analyticalrx.dataplatform.auth.access.TenantSchemaResolver;
import com.analyticalrx.dataplatform.auth.model.PlatformUserDetails;
import com.analyticalrx.dataplatform.auth.repository.PharmacyAccessRepository;
import com.analyticalrx.dataplatform.auth.repository.TenantRegistryRepository;
import com.analyticalrx.dataplatform.auth.security.PermissionGuard;
import com.analyticalrx.dataplatform.auth.security.PharmacyAccessGuard;
import com.analyticalrx.dataplatform.dashboard.controller.RefillsDueDashboardController;
import com.analyticalrx.dataplatform.dashboard.model.RefillsDueSnapshot;
import com.analyticalrx.dataplatform.dashboard.repository.RefillsDueDashboardRepository;
import com.analyticalrx.dataplatform.identity.IdentityProvenance;
import com.analyticalrx.dataplatform.identity.IdentityReviewReason;
import com.analyticalrx.dataplatform.identity.PatientIdentifierKeyRing;
import com.analyticalrx.dataplatform.identity.PatientIdentityResolver;
import com.analyticalrx.dataplatform.identity.PatientResolutionResult;
import com.analyticalrx.dataplatform.identity.PatientResolutionResult.ResolutionOutcome;
import com.analyticalrx.dataplatform.identity.SourceIdentifierParser;
import com.analyticalrx.dataplatform.identity.SourceIntegrationConfigRepository;
import com.analyticalrx.dataplatform.identity.SourceRxReferenceResolver;
import com.analyticalrx.dataplatform.pharmacy.repository.PharmacyRepository;
import com.analyticalrx.dataplatform.reconciliation.PrimeRxWebhookIngestionService.WebhookIngestionOutcome;
import com.analyticalrx.dataplatform.reconciliation.RefillReconciliationView.ReconciledRefillItem;
import com.analyticalrx.dataplatform.reportupload.RefillsDueWorkflow;
import com.analyticalrx.dataplatform.reportupload.ReportUploadResult;
import com.analyticalrx.dataplatform.reportupload.UploadReceipt;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end verification against an isolated ephemeral PostgreSQL cluster initialized with
 * the repository's migrations and two isolated tenant schemas.
 */
class PatientIdentityAndRefillReconciliationIntegrationTest {

    private static final String INITDB_BIN = "/opt/homebrew/bin/initdb";
    private static final String PG_CTL_BIN = "/opt/homebrew/bin/pg_ctl";
    private static final Path REPO_ROOT = Path.of("/Volumes/Projects/SourceCode/analyticalrx/data-platform");
    private static final Path DOCS_SCHEMA_PATH = Path.of(
            "/Volumes/Projects/SourceCode/analyticalrx/analytical-rx-documentation/schemas/mvp_canonical_event_schema.sql");

    private static Path tempPgDir;
    private static HikariDataSource dataSource;
    private static JdbcTemplate jdbc;
    private static NamedParameterJdbcTemplate namedJdbc;
    private static TransactionTemplate tx;
    private static ObjectMapper objectMapper;

    private static String hmacSecretV1;
    private static String hmacSecretV2;
    private static String encSecretV1;

    private static TenantSchemaResolver tenantSchemas;
    private static SourceIntegrationConfigRepository integrationConfigs;
    private static PatientIdentifierKeyRing keyRing;
    private static PatientIdentityResolver patientResolver;
    private static SourceRxReferenceResolver sourceRxResolver;
    private static PrimeRxRestrictedWebhookProcessor restrictedProcessor;
    private static PrimeRxCanonicalWebhookWriter canonicalWriter;
    private static PrimeRxWebhookIngestionService webhookIngestion;
    private static RefillsDueWorkflow refillsDueWorkflow;
    private static RefillsDueDashboardRepository dashboardRepository;
    private static RefillsDueDashboardController dashboardController;
    private static RefillReconciliationService reconciliationService;
    private static RefillReconciliationController reconciliationController;

    private static final AtomicLong UPLOAD_ID_SEQUENCE = new AtomicLong(5000L);

    @BeforeAll
    static void startIsolatedPostgresAndApplyMigrations() throws Exception {
        Assumptions.assumeTrue(Files.isExecutable(Path.of(INITDB_BIN)) && Files.isExecutable(Path.of(PG_CTL_BIN)),
                "Local PostgreSQL binaries are required for isolated DB integration tests");

        // Keep the Unix socket path short; macOS limits socket paths to about 103 characters.
        tempPgDir = Files.createTempDirectory(Path.of("/tmp"), "arxpg");
        Path dataDir = tempPgDir.resolve("data");
        Path socketDir = tempPgDir.resolve("sock");
        Path logFile = tempPgDir.resolve("postgres.log");
        Files.createDirectories(socketDir);

        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }

        runCommand(List.of(INITDB_BIN, "-D", dataDir.toString(), "-A", "trust", "-U", "postgres", "--encoding=UTF8", "--no-locale"));
        try {
            runCommand(List.of(
                    PG_CTL_BIN, "-D", dataDir.toString(), "-l", logFile.toString(), "-w",
                    "-o", "-F -k " + socketDir + " -h 127.0.0.1 -p " + port,
                    "start"
            ));
        } catch (IllegalStateException startFailure) {
            String serverLog = Files.exists(logFile) ? Files.readString(logFile) : "(no server log)";
            throw new IllegalStateException("Isolated PostgreSQL did not start. Server log:\n" + serverLog, startFailure);
        }

        HikariConfig hikari = new HikariConfig();
        hikari.setJdbcUrl("jdbc:postgresql://127.0.0.1:" + port + "/postgres");
        hikari.setUsername("postgres");
        hikari.setPassword("");
        hikari.setMaximumPoolSize(12);
        dataSource = new HikariDataSource(hikari);

        jdbc = new JdbcTemplate(dataSource);
        namedJdbc = new NamedParameterJdbcTemplate(dataSource);
        tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());

        applyIsolatedSchemasAndMigrations();
        seedTenantsPharmaciesUsersAndIntegrations();

        hmacSecretV1 = randomBase64Key();
        hmacSecretV2 = randomBase64Key();
        encSecretV1 = randomBase64Key();

        tenantSchemas = new TenantSchemaResolver(new TenantRegistryRepository(jdbc));
        integrationConfigs = new SourceIntegrationConfigRepository(jdbc);
        keyRing = PatientIdentifierKeyRing.fromBase64Secrets(
                "hmac-v1", hmacSecretV1, Map.of(),
                "enc-v1", encSecretV1, Map.of()
        );
        patientResolver = new PatientIdentityResolver(namedJdbc, tenantSchemas, keyRing);
        sourceRxResolver = new SourceRxReferenceResolver(jdbc, tenantSchemas, patientResolver);
        restrictedProcessor = new PrimeRxRestrictedWebhookProcessor(
                jdbc, tenantSchemas, integrationConfigs, patientResolver, sourceRxResolver, objectMapper);
        canonicalWriter = new PrimeRxCanonicalWebhookWriter(jdbc, tenantSchemas);
        webhookIngestion = new PrimeRxWebhookIngestionService(restrictedProcessor, canonicalWriter);
        refillsDueWorkflow = new RefillsDueWorkflow(jdbc, tenantSchemas, integrationConfigs, patientResolver, sourceRxResolver);

        PharmacyAccessGuard pharmacyAccessGuard = new PharmacyAccessGuard(new PharmacyAccessRepository(jdbc));
        PharmacyRepository pharmacyRepository = new PharmacyRepository(jdbc, tenantSchemas, pharmacyAccessGuard);
        dashboardRepository = new RefillsDueDashboardRepository(namedJdbc, tenantSchemas);
        dashboardController = new RefillsDueDashboardController(pharmacyRepository, dashboardRepository);
        reconciliationService = new RefillReconciliationService(
                jdbc, tenantSchemas, new PermissionGuard(), pharmacyAccessGuard);
        reconciliationController = new RefillReconciliationController(reconciliationService);
    }

    @AfterAll
    static void stopIsolatedPostgres() throws Exception {
        if (dataSource != null) {
            dataSource.close();
        }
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
     * Proves order-independence of patient identity resolution: whether a PrimeRx webhook arrives
     * before a Refills Due report or the report arrives before the webhook, both resolve to the
     * exact same internal patient_id.
     */
    @Test
    void samePatientResolvesToOneRecordWhetherWebhookOrReportArrivesFirst() throws Exception {
        // Case 1A: Guide-shaped RxBilled webhook first (string Patient.PatientNo), then PatientCreated (root numeric PatientNo), then report.
        String rxBilledJson = guideRxWebhookJson(
                "RxBilled", 8100101L, 1, "200101", "1900000001", "9000001",
                "00353272302", "N", "", "");
        var firstWebhook = assertInstanceOf(
                WebhookIngestionOutcome.Ingested.class,
                webhookIngestion.ingestWebhook("primerx-dev-pharm-001", "msg-order-1a-rx", rxBilledJson)
        );
        Long patientFromWebhookFirst = firstWebhook.minimizedEnvelope().internalPatientId();
        assertNotNull(patientFromWebhookFirst);
        assertNotNull(firstWebhook.minimizedEnvelope().fillReferenceToken());

        String patientCreatedJson = guidePatientEventJson("PatientCreated", 200101L);
        var rootPatientWebhook = assertInstanceOf(
                WebhookIngestionOutcome.Ingested.class,
                webhookIngestion.ingestWebhook("primerx-dev-pharm-001", "msg-order-1a-pat", patientCreatedJson)
        );
        assertEquals(patientFromWebhookFirst, rootPatientWebhook.minimizedEnvelope().internalPatientId());

        long upload1A = importRefillsDueReport(1L, "PHARM-001", """
                PATIENTNO\tRXNO\tNREFILL\tNDC\tQuant\tDAYS\tRefDuedate
                200101\t8100101\t0\t00353272302\t30\t30\t12/30/2026
                """);
        Long reportPatient1A = jdbc.queryForObject(
                "select patient_id from tenant_analyticalrx_dev.stg_primerx_refills_due where upload_id = ? and source_row_number = 1",
                Long.class, upload1A);
        String reportFillToken1A = jdbc.queryForObject(
                "select verified_fill_reference_token from tenant_analyticalrx_dev.stg_primerx_refills_due where upload_id = ? and source_row_number = 1",
                String.class, upload1A);
        assertEquals(patientFromWebhookFirst, reportPatient1A);
        assertEquals(firstWebhook.minimizedEnvelope().fillReferenceToken(), reportFillToken1A);

        // Case 1B: Refills Due report first, then guide-shaped RxSaved webhook second.
        long upload1B = importRefillsDueReport(1L, "PHARM-001", """
                PATIENTNO\tRXNO\tNREFILL\tNDC\tQuant\tDAYS\tRefDuedate
                200202\t8100202\t0\t00353272302\t30\t30\t12/31/2026
                """);
        Long patientFromReportFirst = jdbc.queryForObject(
                "select patient_id from tenant_analyticalrx_dev.stg_primerx_refills_due where upload_id = ? and source_row_number = 1",
                Long.class, upload1B);
        String fillTokenFromReportFirst = jdbc.queryForObject(
                "select verified_fill_reference_token from tenant_analyticalrx_dev.stg_primerx_refills_due where upload_id = ? and source_row_number = 1",
                String.class, upload1B);
        assertNotNull(patientFromReportFirst);
        assertNotNull(fillTokenFromReportFirst);
        assertNotEquals(patientFromWebhookFirst, patientFromReportFirst);

        String secondWebhookJson = guideRxWebhookJson(
                "RxSaved", 8100202L, 1, "200202", "1900000001", "9000001",
                "00353272302", "N", "", "");
        var secondWebhook = assertInstanceOf(
                WebhookIngestionOutcome.Ingested.class,
                webhookIngestion.ingestWebhook("primerx-dev-pharm-001", "msg-order-1b-rx", secondWebhookJson)
        );
        assertEquals(patientFromReportFirst, secondWebhook.minimizedEnvelope().internalPatientId());
        assertEquals(fillTokenFromReportFirst, secondWebhook.minimizedEnvelope().fillReferenceToken());
    }

    /**
     * Proves concurrency safety, idempotency, and zero-duplicate key rotation: simultaneous threads
     * submitting webhooks and reports for the same PatientNo create exactly one source mapping,
     * preserve full provenance for every input, and keep matching after rotating HMAC/AES keys.
     */
    @Test
    void concurrentAndRepeatedInputsCreateOneSourceMappingPreserveProvenanceAndSurviveKeyRotation() throws Exception {
        int workerCount = 8;
        ExecutorService pool = Executors.newFixedThreadPool(workerCount);
        CountDownLatch readyLatch = new CountDownLatch(workerCount);
        CountDownLatch startLatch = new CountDownLatch(1);

        List<Callable<Long>> tasks = new ArrayList<>();
        for (int i = 0; i < workerCount; i++) {
            final int index = i;
            tasks.add(() -> {
                readyLatch.countDown();
                assertTrue(startLatch.await(10, TimeUnit.SECONDS));
                if (index % 2 == 0) {
                    String webhook = guideRxWebhookJson(
                            "RxSaved", 8200303L, 1, "200303", "1900000001", "9000001",
                            "00353272302", "N", "", "");
                    var outcome = assertInstanceOf(
                            WebhookIngestionOutcome.Ingested.class,
                            tx.execute(status -> webhookIngestion.ingestWebhook(
                                    "primerx-dev-pharm-001", "msg-concurrent-" + index, webhook))
                    );
                    return outcome.minimizedEnvelope().internalPatientId();
                } else {
                    long uploadId = importRefillsDueReport(1L, "PHARM-001", """
                            PATIENTNO\tRXNO\tNREFILL\tNDC\tQuant\tDAYS\tRefDuedate
                            200303\t8200303\t0\t00353272302\t30\t30\t12/30/2026
                            """);
                    return jdbc.queryForObject(
                            "select patient_id from tenant_analyticalrx_dev.stg_primerx_refills_due where upload_id = ? and source_row_number = 1",
                            Long.class, uploadId);
                }
            });
        }

        List<Future<Long>> futures = new ArrayList<>();
        for (Callable<Long> task : tasks) {
            futures.add(pool.submit(task));
        }
        assertTrue(readyLatch.await(10, TimeUnit.SECONDS));
        startLatch.countDown();

        List<Long> resolvedPatientIds = new ArrayList<>();
        for (Future<Long> future : futures) {
            resolvedPatientIds.add(future.get(15, TimeUnit.SECONDS));
        }
        pool.shutdown();

        long canonicalPatientId = resolvedPatientIds.getFirst();
        for (Long id : resolvedPatientIds) {
            assertEquals(canonicalPatientId, id);
        }

        // Replay msg-concurrent-0 again (idempotent retry).
        String replayWebhook = guideRxWebhookJson(
                "RxSaved", 8200303L, 1, "200303", "1900000001", "9000001",
                "00353272302", "N", "", "");
        var replayed = assertInstanceOf(
                WebhookIngestionOutcome.Ingested.class,
                webhookIngestion.ingestWebhook("primerx-dev-pharm-001", "msg-concurrent-0", replayWebhook)
        );
        assertTrue(replayed.canonicalResult().duplicate());
        assertEquals(canonicalPatientId, replayed.minimizedEnvelope().internalPatientId());

        Long sourceRefCount = jdbc.queryForObject(
                "select count(*) from tenant_analyticalrx_dev.patient_source_reference where tenant_id = 1 and patient_id = ?",
                Long.class, canonicalPatientId);
        assertEquals(1L, sourceRefCount);

        Long provenanceCount = jdbc.queryForObject(
                "select count(*) from tenant_analyticalrx_dev.patient_source_provenance where tenant_id = 1 and patient_id = ?",
                Long.class, canonicalPatientId);
        assertEquals((long) workerCount, provenanceCount);

        // Verify lookup key rotation upgrades the existing mapping in place without creating a second patient,
        // and verify encrypted original identifier retrieval writes an audit record.
        PatientIdentifierKeyRing rotatedRing = PatientIdentifierKeyRing.fromBase64Secrets(
                "hmac-v2", hmacSecretV2, Map.of("hmac-v1", hmacSecretV1),
                "enc-v1", encSecretV1, Map.of()
        );
        PatientIdentityResolver rotatedResolver = new PatientIdentityResolver(namedJdbc, tenantSchemas, rotatedRing);
        var rotatedResolution = assertInstanceOf(
                PatientResolutionResult.Resolved.class,
                tx.execute(status -> rotatedResolver.resolvePatientNumber(
                        1L,
                        "primerx",
                        "installation:pilot-inst-1:pharmacy:PHARM-001",
                        true,
                        SourceIdentifierParser.fromReportCell("200303"),
                        IdentityProvenance.forWebhook("message:msg-post-rotation", 101L, null)
                ))
        );
        assertEquals(canonicalPatientId, rotatedResolution.patientId());
        assertEquals(ResolutionOutcome.KEY_ROTATED_MATCH, rotatedResolution.outcome());

        String upgradedKeyId = jdbc.queryForObject(
                "select lookup_key_id from tenant_analyticalrx_dev.patient_source_reference where id = ?",
                String.class, rotatedResolution.patientSourceReferenceId());
        assertEquals("hmac-v2", upgradedKeyId);

        PlatformUserDetails complianceReviewer = user(10L, 1L, Set.of("COMPLIANCE_ADMIN"), Set.of("patient_identity.review.read"));
        String retrievedOriginal = tx.execute(status -> rotatedResolver.retrieveOriginalIdentifierForApprovedWorkflow(
                complianceReviewer, rotatedResolution.patientSourceReferenceId(), "pilot_billing_claim_verification"));
        assertEquals("200303", retrievedOriginal);

        Long auditCount = jdbc.queryForObject(
                """
                select count(*) from control_plane.app_access_audit_event
                where tenant_id = 1 and resource_type = 'patient_source_reference' and resource_id = ?
                """,
                Long.class, Long.toString(rotatedResolution.patientSourceReferenceId()));
        assertEquals(1L, auditCount);
    }

    /**
     * Proves strict isolation across tenants and issuing scopes: the same vendor PatientNo ("130")
     * in Tenant A, Tenant B, or a different pharmacy issuing scope always creates separate internal patients.
     */
    @Test
    void identicalPatientNumbersAcrossTenantsAndIssuingScopesStayIndependent() throws Exception {
        // Tenant 1, Pharmacy PHARM-001
        var tenant1Pharm1 = assertInstanceOf(
                WebhookIngestionOutcome.Ingested.class,
                webhookIngestion.ingestWebhook("primerx-dev-pharm-001", "msg-scope-t1-p1",
                        guideRxWebhookJson("RxSaved", 8300001L, 0, "130", "1900000001", "9000001", "00353272302", "N", "", ""))
        );

        // Tenant 1, Pharmacy PHARM-002 (independent pharmacy-local numbering scope on same tenant)
        var tenant1Pharm2 = assertInstanceOf(
                WebhookIngestionOutcome.Ingested.class,
                webhookIngestion.ingestWebhook("primerx-dev-pharm-002", "msg-scope-t1-p2",
                        guideRxWebhookJson("RxSaved", 8300001L, 0, "130", "1900000002", "9000002", "00353272302", "N", "", ""))
        );

        // Tenant 2 (tenant_beta_test), same PatientNo "130"
        var tenant2Pharm1 = assertInstanceOf(
                WebhookIngestionOutcome.Ingested.class,
                webhookIngestion.ingestWebhook("primerx-beta-pharm-001", "msg-scope-t2-p1",
                        guideRxWebhookJson("RxSaved", 8300001L, 0, "130", "2900000001", "8000001", "00353272302", "N", "", ""))
        );

        Long p1 = tenant1Pharm1.minimizedEnvelope().internalPatientId();
        Long p2 = tenant1Pharm2.minimizedEnvelope().internalPatientId();
        Long pBeta = tenant2Pharm1.minimizedEnvelope().internalPatientId();

        assertNotNull(p1);
        assertNotNull(p2);
        assertNotNull(pBeta);
        assertNotEquals(p1, p2, "Same PatientNo in different pharmacy-local issuing scopes must create distinct patients");

        // Verify tenant consistency is enforced by database composite foreign keys.
        assertThrows(Exception.class, () -> jdbc.update("""
                insert into tenant_analyticalrx_dev.patient_source_reference (
                    tenant_id, patient_id, source_system, issuing_scope, identifier_type,
                    exact_lookup_token, lookup_key_id, established_by_source_kind, established_by_reference_key
                )
                values (999, ?, 'primerx', 'installation:wrong', 'PATIENT_NO', ?, 'hmac-v1', 'WEBHOOK', 'invalid-fk')
                """, p1, "a".repeat(64)));
    }

    /**
     * Proves patient matching and fill matching stay separate: one patient with multiple Rx numbers
     * or adjacent refill cycles gets distinct fill_reference_tokens, while an unconfirmed pharmacy
     * (refill_cycle_mapping = UNCONFIRMED) skips automatic fill linking.
     */
    @Test
    void multiplePrescriptionsAndAdjacentRefillCyclesProduceSeparateMatchesWhileUnconfirmedPharmacySkipsAutoLink() throws Exception {
        // Patient "200404" in PHARM-001 has Rx 8400100 cycles 1 & 2, plus Rx 8400200 cycle 1.
        long uploadId = importRefillsDueReport(1L, "PHARM-001", """
                PATIENTNO\tRXNO\tNREFILL\tNDC\tQuant\tDAYS\tRefDuedate
                200404\t8400100\t0\t00353272302\t30\t30\t12/30/2026
                200404\t8400100\t1\t00353272302\t30\t30\t12/31/2026
                200404\t8400200\t0\t99999001101\t60\t30\t12/30/2026
                """);

        var rows = jdbc.queryForList("""
                select source_row_number, patient_id, verified_fill_reference_token, fill_reconciliation_status
                from tenant_analyticalrx_dev.stg_primerx_refills_due
                where upload_id = ? order by source_row_number
                """, uploadId);
        assertEquals(3, rows.size());

        Long patRow1 = (Long) rows.get(0).get("patient_id");
        Long patRow2 = (Long) rows.get(1).get("patient_id");
        Long patRow3 = (Long) rows.get(2).get("patient_id");
        assertEquals(patRow1, patRow2);
        assertEquals(patRow1, patRow3);

        String fill1 = (String) rows.get(0).get("verified_fill_reference_token");
        String fill2 = (String) rows.get(1).get("verified_fill_reference_token");
        String fill3 = (String) rows.get(2).get("verified_fill_reference_token");
        assertNotNull(fill1);
        assertNotNull(fill2);
        assertNotNull(fill3);
        assertNotEquals(fill1, fill2, "Adjacent refill cycles on same Rx must have distinct fill tokens");
        assertNotEquals(fill1, fill3, "Different prescriptions for same patient must have distinct fill tokens");
        assertNotEquals(fill2, fill3);

        // Cycles 1 and 2 of Rx 8400100 share one prescription_reference_token, distinct from Rx 8400200.
        String rxTok1 = jdbc.queryForObject(
                "select prescription_reference_token from tenant_analyticalrx_dev.source_rx_reference where fill_reference_token = ?",
                String.class, fill1);
        String rxTok2 = jdbc.queryForObject(
                "select prescription_reference_token from tenant_analyticalrx_dev.source_rx_reference where fill_reference_token = ?",
                String.class, fill2);
        String rxTok3 = jdbc.queryForObject(
                "select prescription_reference_token from tenant_analyticalrx_dev.source_rx_reference where fill_reference_token = ?",
                String.class, fill3);
        assertEquals(rxTok1, rxTok2);
        assertNotEquals(rxTok1, rxTok3);

        // PHARM-003 has refill_cycle_mapping = 'UNCONFIRMED': patient resolves, but automatic fill linking stays disabled!
        long unconfirmedUpload = importRefillsDueReport(1L, "PHARM-003", """
                PATIENTNO\tRXNO\tNREFILL\tNDC\tQuant\tDAYS\tRefDuedate
                300901\t8499001\t0\t00353272302\t30\t30\t12/30/2026
                """);
        Map<String, Object> unconfirmedRow = jdbc.queryForMap("""
                select patient_id, verified_fill_reference_token, patient_resolution_status, fill_reconciliation_status
                from tenant_analyticalrx_dev.stg_primerx_refills_due
                where upload_id = ? and source_row_number = 1
                """, unconfirmedUpload);
        assertNotNull(unconfirmedRow.get("patient_id"));
        assertNull(unconfirmedRow.get("verified_fill_reference_token"));
        assertEquals("RESOLVED", unconfirmedRow.get("patient_resolution_status"));
        assertEquals("UNCONFIRMED_CYCLE_MAPPING", unconfirmedRow.get("fill_reconciliation_status"));
    }

    /**
     * Proves fail-safe review routing: missing PatientNo, leading-zero differences ("00123" vs "123"),
     * pharmacy NPI/NABP mismatches, and conflicting patient-Rx mappings all create OPEN review rows
     * instead of silently guessing or merging records.
     */
    @Test
    void missingIdsLeadingZeroDifferencesAndConflictingMappingsRouteToReview() throws Exception {
        // 1. Leading-zero preservation when "00456" arrives first, and exact match on second "00456".
        var leadingZeroOriginal = assertInstanceOf(
                WebhookIngestionOutcome.Ingested.class,
                webhookIngestion.ingestWebhook("primerx-dev-pharm-001", "msg-lz-00456-1",
                        guideRxWebhookJson("RxSaved", 8500456L, 0, "00456", "1900000001", "9000001", "00353272302", "N", "", ""))
        );
        Long patient00456 = leadingZeroOriginal.minimizedEnvelope().internalPatientId();
        assertNotNull(patient00456);

        // Now "456" (without leading zeros) arrives in the same scope -> distinct, routed to LEADING_ZERO_AMBIGUITY review!
        var leadingZeroVariant = assertInstanceOf(
                WebhookIngestionOutcome.Ingested.class,
                webhookIngestion.ingestWebhook("primerx-dev-pharm-001", "msg-lz-456-ambig",
                        guideRxWebhookJson("RxSaved", 8500457L, 0, "456", "1900000001", "9000001", "00353272302", "N", "", ""))
        );
        assertNull(leadingZeroVariant.minimizedEnvelope().internalPatientId());
        assertEquals("needs_review", leadingZeroVariant.minimizedEnvelope().dataQualityStatus());
        assertEquals("LEADING_ZERO_AMBIGUITY", reviewReasonById(leadingZeroVariant.reviewId()));

        // Reverse direction: "123" registered first, then "00123" arrives in report -> LEADING_ZERO_AMBIGUITY review!
        var plain123 = assertInstanceOf(
                WebhookIngestionOutcome.Ingested.class,
                webhookIngestion.ingestWebhook("primerx-dev-pharm-001", "msg-lz-123-first",
                        guideRxWebhookJson("RxSaved", 8500123L, 1, "123", "1900000001", "9000001", "00353272302", "N", "", ""))
        );
        assertNotNull(plain123.minimizedEnvelope().internalPatientId());

        // Also register Patient "789" cleanly so we can test prescription-to-patient conflict on Rx 8500123!
        var plain789 = assertInstanceOf(
                WebhookIngestionOutcome.Ingested.class,
                webhookIngestion.ingestWebhook("primerx-dev-pharm-001", "msg-conflict-789",
                        guideRxWebhookJson("RxSaved", 8500789L, 0, "789", "1900000001", "9000001", "00353272302", "N", "", ""))
        );
        assertNotNull(plain789.minimizedEnvelope().internalPatientId());

        // Mark a disputed patient_source_reference ("999") as status = 'conflict' to verify CONFLICTING_MAPPING review.
        var plain999 = assertInstanceOf(
                WebhookIngestionOutcome.Ingested.class,
                webhookIngestion.ingestWebhook("primerx-dev-pharm-001", "msg-conflict-999-init",
                        guideRxWebhookJson("RxSaved", 8500999L, 0, "999", "1900000001", "9000001", "00353272302", "N", "", ""))
        );
        jdbc.update("update tenant_analyticalrx_dev.patient_source_reference set status = 'conflict' where patient_id = ?",
                plain999.minimizedEnvelope().internalPatientId());

        // Import a report containing:
        // Row 1: Missing PATIENTNO -> MISSING_IDENTIFIER
        // Row 2: "00123" when "123" exists -> LEADING_ZERO_AMBIGUITY
        // Row 3: "999" (disputed mapping) -> CONFLICTING_MAPPING
        // Row 4: "789" claiming Rx "8500123" (already owned by patient "123"!) -> PRESCRIPTION_PATIENT_CONFLICT
        // Row 5: "123" with leading-zero RXNO "08500123" -> LEADING_ZERO_AMBIGUITY on Rx
        long reviewUploadId = importRefillsDueReport(1L, "PHARM-001", """
                PATIENTNO\tRXNO\tNREFILL\tNDC\tQuant\tDAYS\tRefDuedate
                \t8599991\t0\t00353272302\t30\t30\t12/30/2026
                00123\t8599992\t0\t00353272302\t30\t30\t12/30/2026
                999\t8599993\t0\t00353272302\t30\t30\t12/30/2026
                789\t8500123\t0\t00353272302\t30\t30\t12/30/2026
                123\t08500123\t0\t00353272302\t30\t30\t12/30/2026
                """);

        var reportRows = jdbc.queryForList("""
                select source_row_number, patient_id, verified_fill_reference_token,
                       patient_resolution_status, fill_reconciliation_status
                from tenant_analyticalrx_dev.stg_primerx_refills_due
                where upload_id = ? order by source_row_number
                """, reviewUploadId);
        assertEquals(5, reportRows.size());
        for (Map<String, Object> row : reportRows) {
            assertNull(row.get("verified_fill_reference_token"),
                    "Ambiguous or conflicting row " + row.get("source_row_number") + " must not auto-link fill token");
            assertEquals("NEEDS_REVIEW", row.get("fill_reconciliation_status"));
        }
        assertNull(reportRows.get(0).get("patient_id"));
        assertNull(reportRows.get(1).get("patient_id"));
        assertNull(reportRows.get(2).get("patient_id"));

        List<String> recordedReasons = jdbc.queryForList("""
                select reason_code from tenant_analyticalrx_dev.patient_identity_review
                where upload_id = ? order by source_row_number
                """, String.class, reviewUploadId);
        assertEquals(List.of(
                "MISSING_IDENTIFIER",
                "LEADING_ZERO_AMBIGUITY",
                "CONFLICTING_MAPPING",
                "PRESCRIPTION_PATIENT_CONFLICT",
                "LEADING_ZERO_AMBIGUITY"
        ), recordedReasons);

        // Webhook with mismatched Pharmacy.NPINo must be quarantined for review.
        var mismatchedPharmacyOutcome = assertInstanceOf(
                WebhookIngestionOutcome.Quarantined.class,
                webhookIngestion.ingestWebhook("primerx-dev-pharm-001", "msg-bad-npi",
                        guideRxWebhookJson("RxBilled", 8599999L, 0, "123", "9999999999", "9000001", "00353272302", "N", "", ""))
        );
        assertEquals(IdentityReviewReason.PHARMACY_IDENTIFIER_MISMATCH, mismatchedPharmacyOutcome.reason());
    }

    /**
     * Proves Refills Due reconciliation semantics: a confirmed RxPickedUp removes ONLY its exact
     * matched fill from the due worklist, whereas RxBilled, RxDelivery, and RxShipped leave it due.
     */
    @Test
    void confirmedPickupRemovesOnlyMatchedFillWhileBillingDeliveryAndShippingLeaveRefillDue() throws Exception {
        // Use dedicated PHARM-002 (America/New_York) so dashboard counts are isolated to this test's latest upload.
        // Today in America/New_York at 2026-12-30T15:00:00Z is 2026-12-30 (Wednesday); tomorrow is 2026-12-31.
        Instant evaluationTime = Instant.parse("2026-12-30T15:00:00Z");

        long uploadId = importRefillsDueReport(1L, "PHARM-002", """
                PATIENTNO\tRXNO\tNREFILL\tNDC\tQuant\tDAYS\tRefDuedate
                500111\t8600101\t0\t00353272302\t30\t30\t12/30/2026
                500111\t8600102\t0\t99999001101\t30\t30\t12/30/2026
                500111\t8600101\t1\t00353272302\t30\t30\t12/31/2026
                """);
        assertTrue(uploadId > 0);

        PlatformUserDetails store2Pharmacist = user(
                2L, 1L, Set.of("PHARMACIST"), Set.of("dashboard.pharmacist.read", "refill_queue.read"));

        // Before any webhooks: 2 due today (Rx 8600101 cycle 1, Rx 8600102 cycle 1), 1 due tomorrow (Rx 8600101 cycle 2), 3 this week.
        RefillsDueSnapshot initialSnapshot = snapshotForPharmacy(store2Pharmacist, "PHARM-002", evaluationTime);
        assertEquals(2L, initialSnapshot.counts().today());
        assertEquals(1L, initialSnapshot.counts().tomorrow());
        assertEquals(3L, initialSnapshot.counts().thisWeek());

        // 1. RxBilled arrives for Rx 8600101 RefillNo 1 -> claim_billed leaves refill due!
        webhookIngestion.ingestWebhook("primerx-dev-pharm-002", "msg-pickup-billed",
                guideRxWebhookJson("RxBilled", 8600101L, 1, "500111", "1900000002", "9000002",
                        "00353272302", "N", "", ""));

        // 2. RxDelivery and RxShipped arrive for Rx 8600102 RefillNo 1 -> retain their own meanings and leave refill due!
        webhookIngestion.ingestWebhook("primerx-dev-pharm-002", "msg-pickup-delivery",
                guideRxWebhookJson("RxDelivery", 8600102L, 1, "500111", "1900000002", "9000002",
                        "99999001101", "N", "", "10:15 AM"));
        webhookIngestion.ingestWebhook("primerx-dev-pharm-002", "msg-pickup-shipped",
                guideRxWebhookJson("RxShipped", 8600102L, 1, "500111", "1900000002", "9000002",
                        "99999001101", "N", "", ""));

        RefillsDueSnapshot afterBillingAndShipping = snapshotForPharmacy(store2Pharmacist, "PHARM-002", evaluationTime);
        assertEquals(2L, afterBillingAndShipping.counts().today(), "Billing, delivery, and shipping must not remove due items");
        assertEquals(1L, afterBillingAndShipping.counts().tomorrow());
        assertEquals(3L, afterBillingAndShipping.counts().thisWeek());

        // 3. Confirmed pickup arrives ONLY for Rx 8600101 RefillNo 1 at 12/30/2026 09:30:00 AM EST (14:30Z <= 15:00Z).
        webhookIngestion.ingestWebhook("primerx-dev-pharm-002", "msg-pickup-confirmed",
                guideRxWebhookJson("WorkflowTransition", 8600101L, 1, "500111", "1900000002", "9000002",
                        "00353272302", "Y", "12/30/2026 09:30:00 AM", "09:30 AM"));

        RefillsDueSnapshot afterPickup = snapshotForPharmacy(store2Pharmacist, "PHARM-002", evaluationTime);
        assertEquals(1L, afterPickup.counts().today(), "Confirmed pickup must remove only its matched fill");
        assertEquals(1L, afterPickup.counts().tomorrow(), "Adjacent refill cycle for same Rx must remain due");
        assertEquals(2L, afterPickup.counts().thisWeek());

        RefillReconciliationView reconciliation = reconciliationService.findPharmacyReconciliation(
                store2Pharmacist, "PHARM-002", evaluationTime);
        assertEquals(3, reconciliation.items().size());

        ReconciledRefillItem item1 = reconciliation.items().get(0);
        assertTrue(item1.pickedUp());
        assertFalse(item1.due());
        assertEquals(List.of("claim_billed", "fulfillment_picked_up"), item1.observedCanonicalEvents());

        ReconciledRefillItem item2 = reconciliation.items().get(1);
        assertFalse(item2.pickedUp());
        assertTrue(item2.due());
        assertEquals(List.of("fulfillment_delivery", "fulfillment_shipped"), item2.observedCanonicalEvents());

        ReconciledRefillItem item3 = reconciliation.items().get(2);
        assertFalse(item3.pickedUp());
        assertTrue(item3.due());
        assertEquals(List.of(), item3.observedCanonicalEvents());
    }

    /**
     * Proves security and HIPAA hygiene: unauthorized tenants/pharmacies are denied (403/404),
     * and raw vendor identifiers (PatientNo, RxNo, RefillNo) never leak into logs or dashboard JSON.
     */
    @Test
    void unauthorizedTenantAndPharmacyAccessIsDeniedAndIdentifiersStayOutOfLogsAndResponses() throws Exception {
        Logger rootLogger = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        ListAppender<ILoggingEvent> logCapture = new ListAppender<>();
        logCapture.start();
        rootLogger.addAppender(logCapture);

        List<String> forbiddenMarkers = List.of(
                "PAT-SENTINEL-99182",
                "87654321",
                "SentinelFirstPhi",
                "SentinelLastPhi",
                "04/19/1984",
                "MBR-SENTINEL-55321",
                "000-99-8877",
                "SENTINEL_CLINICAL_NOTE_PHI",
                "SENTINEL_SIG_DIRECTIONS_PHI",
                "999 Sentinel Elm Street"
        );

        try {
            String sentinelRxWebhook = """
                    {
                      "Event": "RxBilled",
                      "RxNo": 87654321,
                      "RefillNo": 1,
                      "AuthRefills": 2,
                      "DaysSupply": 30,
                      "DateFilled": "12/30/2026 08:00:00 AM",
                      "DateOrdered": "12/29/2026 08:00:00 AM",
                      "Status": "Billed",
                      "QtyOrdered": 30.0,
                      "QtyDispensed": 30.0,
                      "QtyRemaining": 30.0,
                      "Sig": "SENTINEL_SIG_DIRECTIONS_PHI",
                      "PickedUp": "N",
                      "DatePicked": "",
                      "TimePicked": "",
                      "PrescriptionNotes": "SENTINEL_CLINICAL_NOTE_PHI",
                      "TotalRxAmount": 42.50,
                      "BillType": "Insurance",
                      "LabelPrinted": "Y",
                      "PharmVerificationDone": "Y",
                      "CopayPaid": "Y",
                      "Drug": {
                        "NDC": "00353272302",
                        "DrugName": "IBUPROFEN 200MG TAB",
                        "Form": "TAB",
                        "ManufacturerName": "YORK PHARM"
                      },
                      "Patient": {
                        "PatientNo": "PAT-SENTINEL-99182",
                        "FirstName": "SentinelFirstPhi",
                        "LastName": "SentinelLastPhi",
                        "DOB": "04/19/1984",
                        "Address": {
                          "StreetLine1": "999 Sentinel Elm Street",
                          "City": "Sampleville",
                          "State": "NY",
                          "ZipCode": "11111"
                        }
                      },
                      "Pharmacy": {
                        "NPINo": "1900000002",
                        "NABP": "9000002",
                        "Name": "Store Two"
                      }
                    }
                    """;

            var rxOutcome = assertInstanceOf(
                    WebhookIngestionOutcome.Ingested.class,
                    webhookIngestion.ingestWebhook("primerx-dev-pharm-002", "msg-phi-sentinel-rx", sentinelRxWebhook)
            );

            String sentinelPatientUpdate = """
                    {
                      "Event": "PatientInfoUpdated",
                      "PatientNo": "PAT-SENTINEL-99182",
                      "FirstName": "SentinelFirstPhi",
                      "LastName": "SentinelLastPhi",
                      "DateOfBirth": "04/19/1984",
                      "SocialSecurityNumber": "000-99-8877",
                      "Notes": "SENTINEL_CLINICAL_NOTE_PHI",
                      "Insurance": [
                        {
                          "InsCode": "BIN1",
                          "InsuranceID": "MBR-SENTINEL-55321"
                        }
                      ]
                    }
                    """;
            webhookIngestion.ingestWebhook("primerx-dev-pharm-002", "msg-phi-sentinel-pat", sentinelPatientUpdate);

            // Also trigger a malformed JSON failure containing a sentinel marker to ensure error logs do not echo input!
            assertThrows(IllegalArgumentException.class, () ->
                    webhookIngestion.ingestWebhook("primerx-dev-pharm-002", "msg-phi-malformed", "{PAT-SENTINEL-99182"));

            importRefillsDueReport(1L, "PHARM-002", """
                    PATIENTNO\tRXNO\tNREFILL\tNDC\tQuant\tDAYS\tRefDuedate\tPatName
                    PAT-SENTINEL-99182\t87654321\t0\t00353272302\t30\t30\t12/30/2026\tSentinelLastPhi, SentinelFirstPhi
                    """);

            // 1. Verify RBAC denials:
            // Pharmacist assigned ONLY to PHARM-002 must be denied PHARM-001.
            PlatformUserDetails pharm2OnlyPharmacist = user(
                    2L, 1L, Set.of("PHARMACIST"), Set.of("dashboard.pharmacist.read", "refill_queue.read"));
            assertThrows(AccessDeniedException.class, () ->
                    reconciliationController.getPharmacyReconciliation(pharm2OnlyPharmacist, "PHARM-001"));

            // Bookkeeper / Tenant Admin without refill_queue.read or refills dashboard permissions must be denied.
            PlatformUserDetails bookkeeper = user(
                    3L, 1L, Set.of("BOOKKEEPER"), Set.of("dashboard.bookkeeper.read", "finance.summary.read"));
            assertThrows(AccessDeniedException.class, () ->
                    dashboardController.snapshots(bookkeeper));
            assertThrows(AccessDeniedException.class, () ->
                    reconciliationController.getPharmacyReconciliation(bookkeeper, "PHARM-002"));

            PlatformUserDetails tenantAdmin = user(
                    4L, 1L, Set.of("TENANT_ADMIN"), Set.of("dashboard.compliance.read", "tenant.users.read"));
            assertThrows(AccessDeniedException.class, () ->
                    dashboardController.snapshots(tenantAdmin));
            assertThrows(AccessDeniedException.class, () ->
                    reconciliationController.getPharmacyReconciliation(tenantAdmin, "PHARM-002"));

            // Tenant 2 Owner requesting Tenant 1 pharmacy PHARM-002 gets 404 (isolated to tenant_beta_test schema).
            PlatformUserDetails tenant2Owner = user(
                    20L, 2L, Set.of("OWNER"), Set.of("dashboard.owner.read", "refill_queue.read"));
            assertThrows(ResponseStatusException.class, () ->
                    reconciliationController.getPharmacyReconciliation(tenant2Owner, "PHARM-002"));

            // 2. Verify authorized responses & minimized payload contain ZERO PHI / raw vendor identifiers:
            String minimizedJson = rxOutcome.serializedMinimizedJson();
            String dashboardJson = objectMapper.writeValueAsString(dashboardController.snapshots(pharm2OnlyPharmacist).getBody());
            String reconciliationJson = objectMapper.writeValueAsString(
                    reconciliationController.getPharmacyReconciliation(pharm2OnlyPharmacist, "PHARM-002").getBody());

            for (String marker : forbiddenMarkers) {
                assertFalse(minimizedJson.contains(marker), "Minimized queue payload leaked marker: " + marker);
                assertFalse(dashboardJson.contains(marker), "Dashboard response leaked marker: " + marker);
                assertFalse(reconciliationJson.contains(marker), "Reconciliation response leaked marker: " + marker);
            }

            // Dashboard aggregate response must not even contain internal patientId or fillReferenceToken fields.
            assertFalse(dashboardJson.contains("patientId"));
            assertFalse(dashboardJson.contains("fillReferenceToken"));
            assertFalse(dashboardJson.contains("fill_"));

            // Captured logs across normal processing and malformed-JSON errors must contain ZERO forbidden markers.
            for (ILoggingEvent event : logCapture.list) {
                String formatted = event.getFormattedMessage();
                for (String marker : forbiddenMarkers) {
                    assertFalse(formatted.contains(marker), "Log output leaked marker: " + marker);
                }
            }
        } finally {
            rootLogger.detachAppender(logCapture);
            logCapture.stop();
        }
    }

    private static long importRefillsDueReport(long tenantId, String pharmacyKey, String tsvContent) throws IOException {
        long uploadId = UPLOAD_ID_SEQUENCE.incrementAndGet();
        jdbc.update("""
                insert into control_plane.upload_receipt
                    (upload_id, tenant_id, pharmacy_key, report_type, object_key, status)
                overriding system value values (?, ?, ?, 'REFILLS_DUE', ?, 'SAVED')
                """, uploadId, tenantId, pharmacyKey, "incoming/" + uploadId);

        UploadReceipt receipt = new UploadReceipt(uploadId, tenantId, pharmacyKey, "REFILLS_DUE", "incoming/" + uploadId);
        ReportUploadResult result = tx.execute(status -> {
            try {
                ReportUploadResult outcome = refillsDueWorkflow.process(
                        receipt, new ByteArrayInputStream(tsvContent.getBytes(StandardCharsets.UTF_8)));
                if (outcome instanceof ReportUploadResult.Processed processed) {
                    jdbc.update("""
                            update control_plane.upload_receipt
                            set status = 'PROCESSED', committed_row_count = ?, updated_at = clock_timestamp()
                            where upload_id = ?
                            """, processed.rowCount(), uploadId);
                }
                return outcome;
            } catch (IOException error) {
                throw new IllegalStateException(error);
            }
        });
        assertInstanceOf(ReportUploadResult.Processed.class, result);
        return uploadId;
    }

    private static RefillsDueSnapshot snapshotForPharmacy(
            PlatformUserDetails user,
            String pharmacyKey,
            Instant openedAt
    ) {
        return dashboardRepository.findSnapshots(user, List.of(pharmacyKey), openedAt).stream()
                .filter(s -> s.pharmacyKey().equals(pharmacyKey))
                .findFirst()
                .orElseThrow();
    }

    private static String reviewReasonById(Long reviewId) {
        assertNotNull(reviewId);
        return jdbc.queryForObject(
                "select reason_code from tenant_analyticalrx_dev.patient_identity_review where id = ?",
                String.class, reviewId);
    }

    private static PlatformUserDetails user(long userId, long tenantId, Set<String> roles, Set<String> permissions) {
        return new PlatformUserDetails(
                userId, tenantId, "user" + userId + "@example.test", "Synthetic User " + userId,
                "", "active", 1, roles, permissions, List.of());
    }

    private static String guideRxWebhookJson(
            String eventType,
            long rxNo,
            int refillNo,
            String patientNo,
            String npiNo,
            String nabp,
            String ndc,
            String pickedUp,
            String datePicked,
            String timePicked
    ) {
        return """
                {
                  "Event": "%s",
                  "RxNo": %d,
                  "RefillNo": %d,
                  "AuthRefills": 3,
                  "DaysSupply": 30,
                  "DateFilled": "12/29/2026 09:00:00 AM",
                  "DateOrdered": "12/28/2026 09:00:00 AM",
                  "Status": "Billed",
                  "QtyOrdered": 30.0,
                  "QtyDispensed": 30.0,
                  "QtyRemaining": 60.0,
                  "Sig": "UD",
                  "PickedUp": "%s",
                  "DatePicked": "%s",
                  "TimePicked": "%s",
                  "PrescriptionNotes": "",
                  "RxOriginCode": "1",
                  "RxOriginDescription": "Written",
                  "DeliveryMethod": "Not Specified",
                  "TotalRxAmount": 19.85,
                  "PrimaryInsurancePaid": 14.85,
                  "SecondaryInsurancePaid": 0.0,
                  "TertiaryInsurancePaid": 0.0,
                  "PatientCopay": 5.0,
                  "PharmVerificationDone": "Y",
                  "BillType": "Insurance",
                  "LabelPrinted": "Y",
                  "FollowupTag": "",
                  "CopayPaid": "Y",
                  "QueueName": "",
                  "Diagnosis": [],
                  "Drug": {
                    "NDC": "%s",
                    "DrugName": "SYNTHETIC DRUG TAB",
                    "Strong": "20MG",
                    "Strength": "",
                    "StrengthUM": "",
                    "Form": "TAB",
                    "ManufacturerName": "SYNTHETIC LABS",
                    "LotNo": "LOT01",
                    "ExpiryDate": "12/31/2027 12:00:00 AM",
                    "SpecificProductID": 149,
                    "Class": "0"
                  },
                  "Patient": {
                    "PatientNo": "%s",
                    "LastName": "SYNTHETIC",
                    "FirstName": "PATIENT",
                    "MiddleInitials": "A",
                    "DOB": "01/01/1990",
                    "Gender": "M",
                    "Address": {
                      "StreetLine1": "100 SYNTHETIC ST",
                      "StreetLine2": "",
                      "City": "TESTVILLE",
                      "State": "NY",
                      "ZipCode": "11111"
                    },
                    "Phone": "5550101000",
                    "WorkPhone": "",
                    "MobileNo": "",
                    "Language": "English",
                    "Email": "patient@example.test",
                    "Category": "None",
                    "DriverLicenseNumber": "",
                    "DriverLicenseExpiry": "",
                    "ExternalId": ""
                  },
                  "Prescriber": null,
                  "RxPayRecords": [],
                  "Pharmacy": {
                    "NPINo": "%s",
                    "NABP": "%s",
                    "Name": "Synthetic Pharmacy",
                    "Address": {
                      "StreetLine1": "200 PHARMACY WAY",
                      "StreetLine2": "",
                      "City": "TESTVILLE",
                      "State": "NY",
                      "ZipCode": "11111"
                    },
                    "Phone": "5550202000",
                    "FaxNo": "5550202001"
                  },
                  "EPrescriptionData": {
                    "MessageID": "",
                    "PrescriberOrderReferenceNumber": "",
                    "PrescriberClinicName": "",
                    "SenderSoftwareProductName": null
                  }
                }
                """.formatted(eventType, rxNo, refillNo, pickedUp, datePicked, timePicked, ndc, patientNo, npiNo, nabp);
    }

    private static String guidePatientEventJson(String eventType, long rootPatientNo) {
        return """
                {
                  "Event": "%s",
                  "PatientNo": %d,
                  "LastName": "SYNTHETIC",
                  "FirstName": "PATIENT",
                  "DateOfBirth": "01/01/1990",
                  "Sex": "M",
                  "Address": [],
                  "Insurance": [
                    {
                      "InsCode": "SYN1",
                      "InsuranceID": "SYN-MEMBER-100"
                    }
                  ],
                  "Allergies": [],
                  "Diagnosis": []
                }
                """.formatted(eventType, rootPatientNo);
    }

    private static void applyIsolatedSchemasAndMigrations() throws IOException {
        jdbc.execute("""
                do $$
                begin
                    if not exists (select 1 from pg_roles where rolname = 'analyticalrx_app_rw') then
                        create role analyticalrx_app_rw;
                    end if;
                    if not exists (select 1 from pg_roles where rolname = 'analyticalrx_data_platform_password_rw') then
                        create role analyticalrx_data_platform_password_rw;
                    end if;
                end
                $$;

                create schema control_plane;

                create table control_plane.tenant_registry (
                    id bigint generated by default as identity primary key,
                    tenant_key text not null unique,
                    display_name text not null,
                    schema_name text not null unique check (schema_name ~ '^tenant_[a-z0-9_]+$'),
                    status text not null default 'active' check (status in ('onboarding', 'active', 'inactive')),
                    created_at timestamptz not null default now(),
                    updated_at timestamptz not null default now()
                );

                create table control_plane.app_user (
                    id bigint generated by default as identity primary key,
                    tenant_id bigint not null references control_plane.tenant_registry(id),
                    display_name text not null,
                    email text not null,
                    password_hash text not null default '',
                    password_algorithm text not null default 'bcrypt',
                    status text not null default 'active',
                    permissions_version integer not null default 1,
                    created_at timestamptz not null default now(),
                    updated_at timestamptz not null default now(),
                    unique (id, tenant_id)
                );

                create table control_plane.user_pharmacy_access (
                    id bigint generated always as identity primary key,
                    user_id bigint not null,
                    tenant_id bigint not null,
                    pharmacy_key text not null,
                    status text not null default 'active',
                    created_at timestamptz not null default now(),
                    updated_at timestamptz not null default now(),
                    foreign key (user_id, tenant_id) references control_plane.app_user(id, tenant_id) on delete cascade,
                    unique (user_id, tenant_id, pharmacy_key)
                );

                create table control_plane.role_definition (
                    id bigint generated always as identity primary key,
                    role_code text not null unique,
                    display_name text not null,
                    description text not null,
                    status text not null default 'active',
                    created_at timestamptz not null default now(),
                    updated_at timestamptz not null default now()
                );

                create table control_plane.permission_definition (
                    id bigint generated always as identity primary key,
                    permission_code text not null unique,
                    display_name text not null,
                    description text not null,
                    status text not null default 'active',
                    created_at timestamptz not null default now(),
                    updated_at timestamptz not null default now()
                );

                create table control_plane.role_permission (
                    role_id bigint not null references control_plane.role_definition(id) on delete cascade,
                    permission_id bigint not null references control_plane.permission_definition(id) on delete cascade,
                    created_at timestamptz not null default now(),
                    primary key (role_id, permission_id)
                );

                create table control_plane.app_access_audit_event (
                    id bigint generated always as identity primary key,
                    user_id bigint references control_plane.app_user(id),
                    tenant_id bigint references control_plane.tenant_registry(id),
                    event_type text not null,
                    resource_type text,
                    resource_id text,
                    status text not null default 'success',
                    details jsonb,
                    created_at timestamptz not null default now()
                );

                create table control_plane.upload_receipt (
                    upload_id bigint generated always as identity primary key,
                    tenant_id bigint not null references control_plane.tenant_registry(id),
                    pharmacy_key text not null,
                    report_type text not null,
                    object_key text not null unique,
                    status varchar(32) not null default 'QUEUED',
                    committed_row_count bigint,
                    safe_error text,
                    created_at timestamptz not null default now(),
                    updated_at timestamptz not null default now()
                );

                insert into control_plane.role_definition (role_code, display_name, description) values
                    ('OWNER', 'Owner', 'Owner'),
                    ('TENANT_ADMIN', 'Tenant Admin', 'Tenant Admin'),
                    ('STORE_MANAGER', 'Store Manager', 'Store Manager'),
                    ('PHARMACIST', 'Pharmacist', 'Pharmacist'),
                    ('TECHNICIAN', 'Technician', 'Technician'),
                    ('BOOKKEEPER', 'Bookkeeper', 'Bookkeeper'),
                    ('COMPLIANCE_ADMIN', 'Compliance Admin', 'Compliance Admin');
                """);

        String canonicalTemplate = Files.readString(DOCS_SCHEMA_PATH);
        jdbc.execute(canonicalTemplate.replace("tenant_template", "tenant_analyticalrx_dev"));
        jdbc.execute("set search_path to public");

        // Apply actual repository manual migrations to tenant_analyticalrx_dev
        String stgRefillsSql = Files.readString(
                REPO_ROOT.resolve("database/manual-migrations/2026-11-30-stg-primerx-refills-due.sql"));
        String dashboardSql = Files.readString(
                REPO_ROOT.resolve("database/manual-migrations/2026-12-30-refills-due-dashboard.sql"));
        String identityReconciliationSql = Files.readString(
                REPO_ROOT.resolve("database/manual-migrations/2026-12-30-patient-identity-and-refill-reconciliation.sql"));

        jdbc.execute(stgRefillsSql);
        jdbc.execute(dashboardSql);
        jdbc.execute(identityReconciliationSql);

        // Also apply the tenant schema tables & migrations to a second isolated tenant schema (tenant_beta_test)
        jdbc.execute(canonicalTemplate.replace("tenant_template", "tenant_beta_test"));
        jdbc.execute("set search_path to public");
        jdbc.execute(stgRefillsSql.replace("tenant_analyticalrx_dev", "tenant_beta_test"));
        jdbc.execute(dashboardSql.replace("tenant_analyticalrx_dev", "tenant_beta_test"));
        jdbc.execute(identityReconciliationSql.replace("tenant_analyticalrx_dev", "tenant_beta_test"));
    }

    private static void seedTenantsPharmaciesUsersAndIntegrations() {
        jdbc.update("""
                insert into control_plane.tenant_registry (id, tenant_key, display_name, schema_name, status)
                values (1, 'analyticalrx-dev', 'AnalyticalRx Dev', 'tenant_analyticalrx_dev', 'active'),
                       (2, 'beta-pharmacy-group', 'Beta Pharmacy Group', 'tenant_beta_test', 'active')
                """);

        jdbc.update("""
                insert into tenant_analyticalrx_dev.tenant (id, tenant_key, display_name, status)
                values (1, 'analyticalrx-dev', 'AnalyticalRx Dev', 'active')
                """);
        jdbc.update("""
                insert into tenant_beta_test.tenant (id, tenant_key, display_name, status)
                values (2, 'beta-pharmacy-group', 'Beta Pharmacy Group', 'active')
                """);

        jdbc.update("""
                insert into tenant_analyticalrx_dev.pharmacy
                    (id, tenant_id, pharmacy_key, source_system, source_pharmacy_id, display_name, npi, ncpdp, state_code, time_zone, status)
                values
                    (101, 1, 'PHARM-001', 'primerx', 'PHARM-001', 'Dev Pharmacy 001', '1900000001', '9000001', 'NY', 'America/New_York', 'active'),
                    (102, 1, 'PHARM-002', 'primerx', 'PHARM-002', 'Dev Pharmacy 002', '1900000002', '9000002', 'NY', 'America/New_York', 'active'),
                    (103, 1, 'PHARM-003', 'primerx', 'PHARM-003', 'Unconfirmed Pilot Pharmacy', '1900000003', '9000003', 'NY', 'America/New_York', 'active')
                """);

        jdbc.update("""
                insert into tenant_beta_test.pharmacy
                    (id, tenant_id, pharmacy_key, source_system, source_pharmacy_id, display_name, npi, ncpdp, state_code, time_zone, status)
                values
                    (201, 2, 'PHARM-BETA-1', 'primerx', 'PHARM-BETA-1', 'Beta Pharmacy 001', '2900000001', '8000001', 'TX', 'America/Chicago', 'active')
                """);

        jdbc.update("""
                insert into control_plane.app_user (id, tenant_id, display_name, email, status)
                values
                    (1, 1, 'Dev Owner', 'owner@dev.test', 'active'),
                    (2, 1, 'Store 2 Pharmacist', 'pharm2@dev.test', 'active'),
                    (3, 1, 'Dev Bookkeeper', 'bookkeeper@dev.test', 'active'),
                    (4, 1, 'Dev Tenant Admin', 'admin@dev.test', 'active'),
                    (10, 1, 'Compliance Reviewer', 'compliance@dev.test', 'active'),
                    (20, 2, 'Beta Owner', 'owner@beta.test', 'active')
                """);

        jdbc.update("""
                insert into control_plane.user_pharmacy_access (user_id, tenant_id, pharmacy_key, status)
                values (2, 1, 'PHARM-002', 'active')
                """);

        // Trusted integration configs:
        // PHARM-001 and PHARM-002 use synthetic verified NREFILL_PLUS_ONE_EQUALS_REFILL_NO for tested refill linking;
        // PHARM-003 uses default UNCONFIRMED to verify automatic linking remains disabled when unconfirmed.
        jdbc.update("""
                insert into control_plane.source_integration_config (
                    integration_key, tenant_id, source_system, installation_key, pharmacy_key,
                    patient_numbering_scope, refill_cycle_mapping, store_encrypted_patient_id, status
                )
                values
                    ('primerx-dev-pharm-001', 1, 'primerx', 'pilot-inst-1', 'PHARM-001', 'PHARMACY', 'NREFILL_PLUS_ONE_EQUALS_REFILL_NO', true, 'active'),
                    ('primerx-dev-pharm-002', 1, 'primerx', 'pilot-inst-2', 'PHARM-002', 'PHARMACY', 'NREFILL_PLUS_ONE_EQUALS_REFILL_NO', false, 'active'),
                    ('primerx-dev-pharm-003', 1, 'primerx', 'pilot-inst-3', 'PHARM-003', 'PHARMACY', 'UNCONFIRMED', false, 'active'),
                    ('primerx-beta-pharm-001', 2, 'primerx', 'beta-inst-1', 'PHARM-BETA-1', 'PHARMACY', 'NREFILL_PLUS_ONE_EQUALS_REFILL_NO', false, 'active')
                """);
    }

    private static String randomBase64Key() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }

    private static void runCommand(List<String> command) throws Exception {
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (!process.waitFor(30, TimeUnit.SECONDS) || process.exitValue() != 0) {
            throw new IllegalStateException("Command failed (" + command.getFirst() + "): " + output);
        }
    }
}
