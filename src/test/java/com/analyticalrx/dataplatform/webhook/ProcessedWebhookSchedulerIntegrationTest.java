package com.analyticalrx.dataplatform.webhook;

import com.analyticalrx.dataplatform.identity.PatientIdentifierKeyRing;
import com.analyticalrx.dataplatform.identity.SourceIntegrationConfigRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.DeleteMessageRequest;
import software.amazon.awssdk.services.sqs.model.DeleteMessageResponse;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.ReceiveMessageRequest;
import software.amazon.awssdk.services.sqs.model.ReceiveMessageResponse;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * End-to-end verification of ProcessedWebhookScheduler + V2 RLS identity & canonical persistence
 * against an isolated ephemeral PostgreSQL cluster running V2 migrations and arx_ingestion_rw.
 */
class ProcessedWebhookSchedulerIntegrationTest {

    private static final String INITDB_BIN = "/opt/homebrew/bin/initdb";
    private static final String PG_CTL_BIN = "/opt/homebrew/bin/pg_ctl";
    private static final Path V2_DIR = Path.of(
            "/Volumes/Projects/SourceCode/analyticalrx/data-platform/database/v2-core-schema");
    private static final String TEST_QUEUE_URL = "https://sqs.us-east-1.amazonaws.com/123456789012/processed-webhooks-dev";

    private static Path tempPgDir;
    private static HikariDataSource adminDs;
    private static HikariDataSource ingestionDs;
    private static JdbcTemplate adminJdbc;
    private static JdbcTemplate ingestionJdbc;
    private static TransactionTemplate ingestionTx;
    private static ProcessedWebhookMessageProcessor messageProcessor;

    private static long tenantId;
    private static long pharmacyId;

    @BeforeAll
    static void setUpCluster() throws Exception {
        Assumptions.assumeTrue(Files.isExecutable(Path.of(INITDB_BIN)) && Files.isExecutable(Path.of(PG_CTL_BIN)),
                "Local PostgreSQL binaries are required for isolated DB verification");

        tempPgDir = Files.createTempDirectory(Path.of("/tmp"), "arxwh");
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

        adminJdbc.execute("create role test_wh_ingestion login nobypassrls in role arx_ingestion_rw;");

        ingestionDs = createDataSource(jdbcUrl, "test_wh_ingestion");
        ingestionJdbc = new JdbcTemplate(ingestionDs);
        ingestionTx = new TransactionTemplate(new DataSourceTransactionManager(ingestionDs));

        tenantId = adminJdbc.queryForObject(
                "insert into control_plane.tenant_registry (tenant_key, display_name) values ('pilot-tenant', 'Pilot Pharmacy Group') returning id",
                Long.class
        );

        TransactionTemplate adminTx = new TransactionTemplate(new DataSourceTransactionManager(adminDs));
        pharmacyId = adminTx.execute(status -> {
            adminJdbc.queryForObject("select set_config('app.tenant_id', ?, true)", String.class, Long.toString(tenantId));
            return adminJdbc.queryForObject(
                    """
                    insert into app.pharmacy (
                        tenant_id, pharmacy_key, source_system, source_pharmacy_id,
                        display_name, npi, ncpdp, state_code, time_zone, status
                    )
                    values (?, 'store_alpha', 'primerx', '1336916493', 'Store Alpha', '1336916493', '5840942', 'NJ', 'America/New_York', 'active')
                    returning id
                    """,
                    Long.class,
                    tenantId
            );
        });

        adminJdbc.update(
                """
                insert into control_plane.source_integration_config (
                    integration_key, tenant_id, source_system, installation_key, pharmacy_key,
                    patient_numbering_scope, refill_cycle_mapping, store_encrypted_patient_id, status
                )
                values ('pilot-store-alpha', ?, 'primerx', 'inst-alpha', 'store_alpha',
                        'PHARMACY', 'UNCONFIRMED', true, 'active')
                """,
                tenantId
        );

        PatientIdentifierKeyRing keyRing = new PatientIdentifierKeyRing(
                "hmac-v1",
                "dGVzdC1obWFjLXNlY3JldC0xMjM0NTY3ODkwMTIzNDU2Nzg5MDEyMzQ1Njc4OTA=",
                "",
                "enc-v1",
                "MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=",
                ""
        );

        SourceIntegrationConfigRepository integrationConfigs = new SourceIntegrationConfigRepository(ingestionJdbc);
        V2PatientIdentityService patientService = new V2PatientIdentityService(ingestionJdbc, keyRing);
        V2SourceRxReferenceService rxService = new V2SourceRxReferenceService(ingestionJdbc, patientService);
        V2CanonicalWebhookWriter canonicalWriter = new V2CanonicalWebhookWriter(ingestionJdbc);

        messageProcessor = new ProcessedWebhookMessageProcessor(
                ingestionJdbc,
                integrationConfigs,
                patientService,
                rxService,
                canonicalWriter,
                new ObjectMapper()
        );
    }

    @AfterAll
    static void tearDownCluster() throws Exception {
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
     * Verifies the primary V2 processed-webhook SQS flow:
     * 1. Polls a PHI-stripped SQS message, fetches the full raw payload from restricted.raw_payload_archive,
     *    resolves patient_id + fill_reference_token, writes app.drug/payer/event_payment/pharmacy_event/prescription_fill,
     *    and deletes the SQS message only after commit.
     * 2. Re-delivering the exact same SQS message is idempotent (no duplicate DB rows).
     * 3. A subsequent RxPickedUp for the same patient/Rx/Refill reuses the same patient_id and flips picked_up_flag = true.
     */
    @Test
    void pollsProcessedQueueResolvesIdentityFromArchiveAndUpsertsPrescriptionFill() throws Exception {
        String billedMessageId = "msg-billed-001";
        String rawBilledPayload = """
                {
                  "meta": {
                    "source": "PrimeRx",
                    "integrationKey": "pilot-store-alpha",
                    "messageId": "msg-billed-001",
                    "requestId": "req-billed-001",
                    "receivedAt": "2026-12-30T15:00:00Z"
                  },
                  "payload": {
                    "Event": "RxBilled",
                    "RxNo": 700101,
                    "RefillNo": 1,
                    "DateOrdered": "12/30/2026 09:00:00 AM",
                    "DateFilled": "12/30/2026 09:30:00 AM",
                    "PickedUp": "N",
                    "DaysSupply": 30,
                    "QtyDispensed": 30,
                    "TotalRxAmount": 42.50,
                    "RxPayRecords": [
                      {
                        "InsuranceName": "Synthetic Health Plan",
                        "BIN": "610014",
                        "PCN": "SYNTHPCN",
                        "BilledAmount": 42.50,
                        "PaidAmount": 32.50,
                        "PatientPay": 10.00,
                        "CopayPaid": 10.00,
                        "Status": "PAID"
                      }
                    ],
                    "Pharmacy": { "NPINo": "1336916493", "NABP": "5840942" },
                    "Patient": { "PatientNo": "009911", "FirstName": "Alice", "LastName": "Synthetic" },
                    "Drug": { "NDC": "00093-7180-01", "DrugName": "Atorvastatin 20mg" }
                  }
                }
                """;
        // Simulate Processor Lambda having archived the raw payload before stripping PHI.
        insertRawArchiveAsProcessor(billedMessageId, "RxBilled", rawBilledPayload);

        // Stripped SQS message published by Processor Lambda (zero PatientNo, zero RxNo).
        String strippedBilledSqsBody = """
                {
                  "meta": {
                    "source": "PrimeRx",
                    "integrationKey": "pilot-store-alpha",
                    "messageId": "msg-billed-001",
                    "requestId": "req-billed-001",
                    "receivedAt": "2026-12-30T15:00:00Z"
                  },
                  "payload": {
                    "Event": "RxBilled",
                    "PickedUp": "N",
                    "DaysSupply": 30
                  }
                }
                """;

        SqsClient mockSqs = mock(SqsClient.class);
        when(mockSqs.receiveMessage(any(ReceiveMessageRequest.class))).thenReturn(
                ReceiveMessageResponse.builder()
                        .messages(Message.builder()
                                .messageId("sqs-id-1")
                                .receiptHandle("rh-billed-1")
                                .body(strippedBilledSqsBody)
                                .build())
                        .build()
        );
        when(mockSqs.deleteMessage(any(DeleteMessageRequest.class)))
                .thenReturn(DeleteMessageResponse.builder().build());

        ProcessedWebhookScheduler scheduler = new ProcessedWebhookScheduler(
                mockSqs, TEST_QUEUE_URL, 10, 0, ingestionTx, messageProcessor);

        Integer patientsBefore = ingestionTx.execute(status -> {
            setTenant();
            return ingestionJdbc.queryForObject("select count(*) from app.patient", Integer.class);
        });

        scheduler.poll();

        // Message deleted only after commit.
        ArgumentCaptor<DeleteMessageRequest> deleteCaptor = ArgumentCaptor.forClass(DeleteMessageRequest.class);
        verify(mockSqs, times(1)).deleteMessage(deleteCaptor.capture());
        assertEquals("rh-billed-1", deleteCaptor.getValue().receiptHandle());

        // Verify V2 canonical + restricted tables under RLS.
        String fillToken = ingestionTx.execute(status -> {
            setTenant();
            assertEquals(patientsBefore + 1, ingestionJdbc.queryForObject("select count(*) from app.patient", Integer.class));
            assertEquals(1, ingestionJdbc.queryForObject("select count(*) from restricted.source_rx_reference where rx_no = '700101'", Integer.class));
            String token = ingestionJdbc.queryForObject(
                    "select fill_reference_token from restricted.source_rx_reference where rx_no = '700101'",
                    String.class);
            assertNotNull(token);
            assertEquals(1, ingestionJdbc.queryForObject("select count(*) from app.ingestion_event where source_event_id = 'msg-billed-001'", Integer.class));
            assertEquals(1, ingestionJdbc.queryForObject(
                    "select count(*) from app.pharmacy_event where fill_reference_token = ? and canonical_event_type = 'claim_billed'",
                    Integer.class, token));
            assertEquals(1, ingestionJdbc.queryForObject("select count(*) from app.payer where payer_bin = '610014'", Integer.class));
            assertEquals(1, ingestionJdbc.queryForObject(
                    "select count(*) from app.event_payment where pharmacy_event_id in (select id from app.pharmacy_event where fill_reference_token = ?) and payment_type = 'insurance' and paid_amount = 32.50",
                    Integer.class, token));
            assertEquals(1, ingestionJdbc.queryForObject(
                    "select count(*) from app.prescription_fill where fill_reference_token = ? and picked_up_flag = false",
                    Integer.class, token));
            return token;
        });
        assertNotNull(fillToken);
        Long patientId = ingestionTx.execute(status -> {
            setTenant();
            return ingestionJdbc.queryForObject(
                    "select patient_id from app.prescription_fill where fill_reference_token = ?",
                    Long.class, fillToken);
        });
        assertNotNull(patientId);

        // Redelivering the exact same message is idempotent (no duplicate rows) and still deletes the message.
        scheduler.poll();
        verify(mockSqs, times(2)).deleteMessage(any(DeleteMessageRequest.class));
        ingestionTx.executeWithoutResult(status -> {
            setTenant();
            assertEquals(1, ingestionJdbc.queryForObject("select count(*) from app.ingestion_event where source_event_id = 'msg-billed-001'", Integer.class));
            assertEquals(1, ingestionJdbc.queryForObject(
                    "select count(*) from app.prescription_fill where fill_reference_token = ?",
                    Integer.class, fillToken));
        });

        // Now deliver RxPickedUp for the same patient + RxNo + RefillNo -> same patient_id, updates prescription_fill.
        String pickupMessageId = "msg-pickup-002";
        String rawPickupPayload = """
                {
                  "meta": {
                    "source": "PrimeRx",
                    "integrationKey": "pilot-store-alpha",
                    "messageId": "msg-pickup-002",
                    "requestId": "req-pickup-002",
                    "receivedAt": "2026-12-30T18:00:00Z"
                  },
                  "payload": {
                    "Event": "RxPickedUp",
                    "RxNo": 700101,
                    "RefillNo": 1,
                    "PickedUp": "Y",
                    "DatePicked": "12/30/2026",
                    "TimePicked": "01:15:00 PM",
                    "Pharmacy": { "NPINo": "1336916493", "NABP": "5840942" },
                    "Patient": { "PatientNo": "009911" }
                  }
                }
                """;
        insertRawArchiveAsProcessor(pickupMessageId, "RxPickedUp", rawPickupPayload);

        String strippedPickupSqsBody = """
                {
                  "meta": {
                    "source": "PrimeRx",
                    "integrationKey": "pilot-store-alpha",
                    "messageId": "msg-pickup-002",
                    "requestId": "req-pickup-002",
                    "receivedAt": "2026-12-30T18:00:00Z"
                  },
                  "payload": { "Event": "RxPickedUp", "PickedUp": "Y" }
                }
                """;
        when(mockSqs.receiveMessage(any(ReceiveMessageRequest.class))).thenReturn(
                ReceiveMessageResponse.builder()
                        .messages(Message.builder()
                                .messageId("sqs-id-2")
                                .receiptHandle("rh-pickup-2")
                                .body(strippedPickupSqsBody)
                                .build())
                        .build()
        );

        scheduler.poll();

        ingestionTx.executeWithoutResult(status -> {
            setTenant();
            assertEquals(patientsBefore + 1, ingestionJdbc.queryForObject("select count(*) from app.patient", Integer.class));
            assertEquals(1, ingestionJdbc.queryForObject(
                    "select count(*) from app.prescription_fill where fill_reference_token = ?",
                    Integer.class, fillToken));
            Boolean pickedUp = ingestionJdbc.queryForObject(
                    "select picked_up_flag from app.prescription_fill where fill_reference_token = ?",
                    Boolean.class,
                    fillToken
            );
            assertTrue(Boolean.TRUE.equals(pickedUp));
            String latestEvent = ingestionJdbc.queryForObject(
                    "select latest_canonical_event_type from app.prescription_fill where fill_reference_token = ?",
                    String.class,
                    fillToken
            );
            assertEquals("fulfillment_picked_up", latestEvent);
        });
    }

    /**
     * Verifies at-least-once delivery safety: when a message fails processing (e.g., unknown integrationKey),
     * the transaction rolls back and the SQS message is NOT deleted so SQS can retry or route it to the DLQ.
     */
    @Test
    void failedMessageIsNotDeletedFromSqsSoItCanRetry() {
        String badBody = """
                {
                  "meta": { "source": "PrimeRx", "integrationKey": "non-existent-integration", "messageId": "msg-bad-1" },
                  "payload": { "Event": "RxBilled" }
                }
                """;

        SqsClient mockSqs = mock(SqsClient.class);
        when(mockSqs.receiveMessage(any(ReceiveMessageRequest.class))).thenReturn(
                ReceiveMessageResponse.builder()
                        .messages(Message.builder()
                                .messageId("sqs-bad-1")
                                .receiptHandle("rh-bad-1")
                                .body(badBody)
                                .build())
                        .build()
        );

        ProcessedWebhookScheduler scheduler = new ProcessedWebhookScheduler(
                mockSqs, TEST_QUEUE_URL, 10, 0, ingestionTx, messageProcessor);

        scheduler.poll();

        verify(mockSqs, never()).deleteMessage(any(DeleteMessageRequest.class));
    }

    /**
     * Verifies direct-intake resilience: if a raw webhook arrives without a pre-existing row in
     * restricted.raw_payload_archive (e.g., if Processor Lambda is bypassed), data-platform archives
     * it directly and resolves a root-level PatientCreated event without a Pharmacy object.
     */
    @Test
    void directIntakeFallbackArchivesRawPayloadWhenProcessorArchiveIsAbsent() {
        String directPatientCreatedBody = """
                {
                  "meta": {
                    "source": "PrimeRx",
                    "integrationKey": "pilot-store-alpha",
                    "messageId": "msg-direct-patient-003",
                    "requestId": "req-direct-003",
                    "receivedAt": "2026-12-30T19:00:00Z"
                  },
                  "payload": {
                    "Event": "PatientCreated",
                    "PatientNo": 884422
                  }
                }
                """;

        SqsClient mockSqs = mock(SqsClient.class);
        when(mockSqs.receiveMessage(any(ReceiveMessageRequest.class))).thenReturn(
                ReceiveMessageResponse.builder()
                        .messages(Message.builder()
                                .messageId("sqs-direct-3")
                                .receiptHandle("rh-direct-3")
                                .body(directPatientCreatedBody)
                                .build())
                        .build()
        );
        when(mockSqs.deleteMessage(any(DeleteMessageRequest.class)))
                .thenReturn(DeleteMessageResponse.builder().build());

        ProcessedWebhookScheduler scheduler = new ProcessedWebhookScheduler(
                mockSqs, TEST_QUEUE_URL, 10, 0, ingestionTx, messageProcessor);

        scheduler.poll();

        verify(mockSqs, times(1)).deleteMessage(any(DeleteMessageRequest.class));
        ingestionTx.executeWithoutResult(status -> {
            setTenant();
            assertEquals(1, ingestionJdbc.queryForObject(
                    "select count(*) from restricted.raw_payload_archive where message_id = 'msg-direct-patient-003'",
                    Integer.class));
            assertEquals(1, ingestionJdbc.queryForObject(
                    "select count(*) from app.ingestion_event where source_event_id = 'msg-direct-patient-003' and patient_id is not null",
                    Integer.class));
        });
    }

    /**
     * Verifies real-world SQS event ordering and claim lifecycle transitions on app.prescription_fill:
     * 1. Out-of-order RxBilled arriving AFTER RxPickedUp backfills net_total/insurance/copay amounts
     *    without regressing picked_up_flag or latest_canonical_event_type.
     * 2. A newer RxReversed sets reversed_flag = true.
     * 3. A subsequent re-bill (newer RxBilled) clears reversed_flag = false and updates net payment amounts.
     */
    @Test
    void outOfOrderBilledAfterPickupAndReversalRebillPreserveAccurateFillStateAndNetPayments() {
        // 1. Out-of-order: RxPickedUp (14:00) arrives BEFORE earlier RxBilled (09:30)
        String pickupFirst = """
                {
                  "meta": { "source": "PrimeRx", "integrationKey": "pilot-store-alpha", "messageId": "ooo-pickup-1", "receivedAt": "2026-12-31T19:00:00Z" },
                  "payload": {
                    "Event": "RxPickedUp", "RxNo": 700901, "RefillNo": 0,
                    "PickedUp": "Y", "DatePicked": "12/31/2026", "TimePicked": "02:00:00 PM",
                    "Pharmacy": { "NPINo": "1336916493", "NABP": "5840942" },
                    "Patient": { "PatientNo": "OOO-101" }
                  }
                }
                """;
        String lateBilled = """
                {
                  "meta": { "source": "PrimeRx", "integrationKey": "pilot-store-alpha", "messageId": "ooo-billed-2", "receivedAt": "2026-12-31T14:30:00Z" },
                  "payload": {
                    "Event": "RxBilled", "RxNo": 700901, "RefillNo": 0,
                    "DateOrdered": "12/31/2026 09:00:00 AM", "DateFilled": "12/31/2026 09:30:00 AM",
                    "PickedUp": "N", "DaysSupply": 30, "QtyDispensed": 30, "TotalRxAmount": 100.00,
                    "RxPayRecords": [
                      { "InsuranceName": "OOO Plan", "BIN": "610055", "PCN": "OOO", "BilledAmount": 100.00, "PaidAmount": 80.00, "CopayPaid": 20.00, "Status": "PAID" }
                    ],
                    "Pharmacy": { "NPINo": "1336916493", "NABP": "5840942" },
                    "Patient": { "PatientNo": "OOO-101" },
                    "Drug": { "NDC": "00093-7180-01", "DrugName": "Atorvastatin 20mg" }
                  }
                }
                """;

        ingestionTx.executeWithoutResult(s -> messageProcessor.processSqsMessage("sqs-ooo-1", pickupFirst));
        ingestionTx.executeWithoutResult(s -> messageProcessor.processSqsMessage("sqs-ooo-2", lateBilled));

        ingestionTx.executeWithoutResult(s -> {
            setTenant();
            var fill = ingestionJdbc.queryForMap("""
                    select f.latest_canonical_event_type, f.picked_up_flag, f.reversed_flag,
                           f.net_total_amount, f.net_insurance_paid_amount, f.net_patient_copay_amount
                    from app.prescription_fill f
                    join restricted.source_rx_reference r
                      on r.tenant_id = f.tenant_id and r.fill_reference_token = f.fill_reference_token
                    where r.rx_no = '700901'
                    """);
            // Late RxBilled must NOT regress latest_canonical_event_type or picked_up_flag,
            // while still backfilling net amounts that were null!
            assertEquals("fulfillment_picked_up", fill.get("latest_canonical_event_type"));
            assertEquals(Boolean.TRUE, fill.get("picked_up_flag"));
            assertEquals(Boolean.FALSE, fill.get("reversed_flag"));
            assertEquals(0, new java.math.BigDecimal("100.00").compareTo((java.math.BigDecimal) fill.get("net_total_amount")));
            assertEquals(0, new java.math.BigDecimal("80.00").compareTo((java.math.BigDecimal) fill.get("net_insurance_paid_amount")));
            assertEquals(0, new java.math.BigDecimal("20.00").compareTo((java.math.BigDecimal) fill.get("net_patient_copay_amount")));
        });

        // 2. Claim reversal followed by a later re-bill updates reversed_flag and replaces net payment amounts
        String reversal = """
                {
                  "meta": { "source": "PrimeRx", "integrationKey": "pilot-store-alpha", "messageId": "ooo-rev-3", "receivedAt": "2026-12-31T20:00:00Z" },
                  "payload": {
                    "Event": "RxReversed", "RxNo": 700901, "RefillNo": 0,
                    "Pharmacy": { "NPINo": "1336916493", "NABP": "5840942" },
                    "Patient": { "PatientNo": "OOO-101" }
                  }
                }
                """;
        ingestionTx.executeWithoutResult(s -> messageProcessor.processSqsMessage("sqs-ooo-3", reversal));
        ingestionTx.executeWithoutResult(s -> {
            setTenant();
            Boolean reversed = ingestionJdbc.queryForObject("""
                    select f.reversed_flag from app.prescription_fill f
                    join restricted.source_rx_reference r
                      on r.tenant_id = f.tenant_id and r.fill_reference_token = f.fill_reference_token
                    where r.rx_no = '700901'
                    """, Boolean.class);
            assertEquals(Boolean.TRUE, reversed);
        });

        String rebill = """
                {
                  "meta": { "source": "PrimeRx", "integrationKey": "pilot-store-alpha", "messageId": "ooo-rebill-4", "receivedAt": "2026-12-31T21:00:00Z" },
                  "payload": {
                    "Event": "RxBilled", "RxNo": 700901, "RefillNo": 0,
                    "DateFilled": "12/31/2026 04:00:00 PM",
                    "TotalRxAmount": 90.00,
                    "RxPayRecords": [
                      { "InsuranceName": "OOO Plan", "BIN": "610055", "PCN": "OOO", "BilledAmount": 90.00, "PaidAmount": 75.00, "CopayPaid": 15.00, "Status": "PAID" }
                    ],
                    "Pharmacy": { "NPINo": "1336916493", "NABP": "5840942" },
                    "Patient": { "PatientNo": "OOO-101" }
                  }
                }
                """;
        ingestionTx.executeWithoutResult(s -> messageProcessor.processSqsMessage("sqs-ooo-4", rebill));
        ingestionTx.executeWithoutResult(s -> {
            setTenant();
            var fill = ingestionJdbc.queryForMap("""
                    select f.reversed_flag, f.net_total_amount, f.net_insurance_paid_amount, f.net_patient_copay_amount
                    from app.prescription_fill f
                    join restricted.source_rx_reference r
                      on r.tenant_id = f.tenant_id and r.fill_reference_token = f.fill_reference_token
                    where r.rx_no = '700901'
                    """);
            assertEquals(Boolean.FALSE, fill.get("reversed_flag"));
            assertEquals(0, new java.math.BigDecimal("90.00").compareTo((java.math.BigDecimal) fill.get("net_total_amount")));
            assertEquals(0, new java.math.BigDecimal("75.00").compareTo((java.math.BigDecimal) fill.get("net_insurance_paid_amount")));
            assertEquals(0, new java.math.BigDecimal("15.00").compareTo((java.math.BigDecimal) fill.get("net_patient_copay_amount")));
        });
    }

    private static void insertRawArchiveAsProcessor(String messageId, String eventType, String rawJson) throws Exception {
        byte[] bytes = rawJson.getBytes(StandardCharsets.UTF_8);
        String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        ingestionTx.executeWithoutResult(status -> {
            setTenant();
            ingestionJdbc.update(
                    """
                    insert into restricted.raw_payload_archive (
                        tenant_id, pharmacy_id, message_id, source_pharmacy_id,
                        source_system, source_event_type, raw_payload, raw_payload_sha256, payload_size_bytes
                    )
                    values (?, ?, ?, 'store_alpha', 'primerx', ?, ?::jsonb, ?, ?)
                    """,
                    tenantId, pharmacyId, messageId, eventType, rawJson, sha, bytes.length
            );
        });
    }

    private static void setTenant() {
        ingestionJdbc.queryForObject("select set_config('app.tenant_id', ?, true)", String.class, Long.toString(tenantId));
    }

    private static HikariDataSource createDataSource(String jdbcUrl, String username) {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(jdbcUrl);
        config.setUsername(username);
        config.setMaximumPoolSize(4);
        return new HikariDataSource(config);
    }

    private static void runCommand(List<String> command) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.redirectErrorStream(true);
        Process process = pb.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        boolean finished = process.waitFor(30, TimeUnit.SECONDS);
        if (!finished || process.exitValue() != 0) {
            throw new IllegalStateException("Command failed: " + String.join(" ", command) + "\n" + output);
        }
    }
}
