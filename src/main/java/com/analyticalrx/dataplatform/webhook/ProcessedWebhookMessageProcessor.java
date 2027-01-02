package com.analyticalrx.dataplatform.webhook;

import com.analyticalrx.dataplatform.identity.IdentityProvenance;
import com.analyticalrx.dataplatform.identity.IdentityReviewReason;
import com.analyticalrx.dataplatform.identity.PatientNumberingScope;
import com.analyticalrx.dataplatform.identity.PatientResolutionResult;
import com.analyticalrx.dataplatform.identity.SourceIdentifierParser;
import com.analyticalrx.dataplatform.identity.SourceIdentifierParser.ExtractedPharmacyIdentifiers;
import com.analyticalrx.dataplatform.identity.SourceIdentifierParser.ParsedIdentifier;
import com.analyticalrx.dataplatform.identity.SourceIntegrationConfig;
import com.analyticalrx.dataplatform.identity.SourceIntegrationConfigRepository;
import com.analyticalrx.dataplatform.identity.SourceRxReferenceResolver.RxFillResolutionResult;
import com.analyticalrx.dataplatform.reconciliation.MinimizedWebhookEnvelope;
import com.analyticalrx.dataplatform.webhook.V2CanonicalWebhookWriter.CanonicalWriteResult;
import com.analyticalrx.dataplatform.webhook.V2CanonicalWebhookWriter.PaymentObservation;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

/**
 * Processes a message polled from the processed-webhooks SQS queue inside a single V2 RLS transaction:
 * 1. Resolves trusted integration configuration from control_plane.source_integration_config.
 * 2. Sets transaction-local PostgreSQL RLS context (app.tenant_id).
 * 3. Loads the archived raw payload from restricted.raw_payload_archive by message_id (or archives
 *    the incoming payload if consuming directly without a prior processor archive).
 * 4. Resolves internal patient_id and prescription/fill tokens inside data-platform.
 * 5. Writes canonical rows to app.drug, app.ingestion_event, app.pharmacy_event, app.prescription_fill.
 */
@Service
public class ProcessedWebhookMessageProcessor {

    private static final Logger log = LoggerFactory.getLogger(ProcessedWebhookMessageProcessor.class);

    private static final DateTimeFormatter PRIMERX_DATETIME_SECONDS =
            DateTimeFormatter.ofPattern("MM/dd/uuuu hh:mm:ss a", Locale.ROOT);
    private static final DateTimeFormatter PRIMERX_DATE_ONLY =
            DateTimeFormatter.ofPattern("MM/dd/uuuu", Locale.ROOT);
    private static final DateTimeFormatter PRIMERX_TIME_SECONDS =
            DateTimeFormatter.ofPattern("hh:mm:ss a", Locale.ROOT);
    private static final DateTimeFormatter PRIMERX_TIME_MINUTES =
            DateTimeFormatter.ofPattern("hh:mm a", Locale.ROOT);

    public sealed interface ProcessingOutcome
            permits ProcessingOutcome.Ingested, ProcessingOutcome.Quarantined {

        record Ingested(
                long tenantId,
                long rawPayloadArchiveId,
                Long internalPatientId,
                CanonicalWriteResult canonicalResult,
                Long reviewId
        ) implements ProcessingOutcome {
        }

        record Quarantined(
                long tenantId,
                long rawPayloadArchiveId,
                long reviewId,
                IdentityReviewReason reason
        ) implements ProcessingOutcome {
        }
    }

    private record ConfiguredPharmacy(
            long id,
            String pharmacyKey,
            String sourcePharmacyId,
            String npi,
            String ncpdp,
            String timeZone
    ) {
    }

    private record ArchivedRawPayload(
            long id,
            String rawJson
    ) {
    }

    private sealed interface PharmacyResolution
            permits PharmacyResolution.Matched, PharmacyResolution.NotRequired, PharmacyResolution.Rejected {
        record Matched(ConfiguredPharmacy pharmacy) implements PharmacyResolution {
        }

        record NotRequired() implements PharmacyResolution {
        }

        record Rejected(IdentityReviewReason reason) implements PharmacyResolution {
        }
    }

    private final JdbcTemplate jdbc;
    private final SourceIntegrationConfigRepository integrationConfigs;
    private final V2PatientIdentityService patientService;
    private final V2SourceRxReferenceService sourceRxService;
    private final V2CanonicalWebhookWriter canonicalWriter;
    private final ObjectMapper objectMapper;

    public ProcessedWebhookMessageProcessor(
            @Qualifier("ingestionJdbcTemplate") JdbcTemplate jdbc,
            SourceIntegrationConfigRepository integrationConfigs,
            V2PatientIdentityService patientService,
            V2SourceRxReferenceService sourceRxService,
            V2CanonicalWebhookWriter canonicalWriter,
            ObjectMapper objectMapper
    ) {
        this.jdbc = jdbc;
        this.integrationConfigs = integrationConfigs;
        this.patientService = patientService;
        this.sourceRxService = sourceRxService;
        this.canonicalWriter = canonicalWriter;
        this.objectMapper = objectMapper;
    }

    /**
     * End-to-end transactional handler for a single processed-webhook SQS message:
     * resolves tenant integration config, sets PostgreSQL RLS context, loads the raw payload from
     * {@code restricted.raw_payload_archive} (or archives it directly if absent), validates pharmacy
     * scope, resolves internal patient and Rx/fill tokens, and writes V2 canonical rows.
     */
    @Transactional(propagation = Propagation.REQUIRED)
    public ProcessingOutcome processSqsMessage(String sqsMessageId, String sqsMessageBody) {
        if (sqsMessageId == null || sqsMessageId.isBlank()) {
            throw new IllegalArgumentException("sqsMessageId is required");
        }

        JsonNode sqsRoot = parseJsonSafely(sqsMessageBody, sqsMessageId);
        JsonNode metaNode = sqsRoot.has("meta") && sqsRoot.get("meta").isObject() ? sqsRoot.get("meta") : null;

        String integrationKey = resolveIntegrationKey(metaNode);
        SourceIntegrationConfig config = integrationConfigs.findActiveByIntegrationKey(integrationKey)
                .orElseThrow(() -> new IllegalArgumentException("Unknown or inactive integration key"));

        long tenantId = config.tenantId();
        setTransactionTenantContext(tenantId);

        String effectiveMessageId = resolveEffectiveMessageId(metaNode, sqsMessageId);

        // Look up the full raw payload archived by the Processor Lambda in restricted.raw_payload_archive.
        // If absent (for example, direct intake queue consumption without a processor), archive this body.
        ArchivedRawPayload archived = findArchivedPayload(tenantId, effectiveMessageId);
        JsonNode effectiveRoot;
        if (archived != null) {
            effectiveRoot = parseJsonSafely(archived.rawJson(), effectiveMessageId);
        } else {
            effectiveRoot = sqsRoot;
        }

        JsonNode effectiveMeta = effectiveRoot.has("meta") && effectiveRoot.get("meta").isObject()
                ? effectiveRoot.get("meta")
                : metaNode;
        JsonNode payloadNode = effectiveRoot.has("payload") && effectiveRoot.get("payload").isObject()
                ? effectiveRoot.get("payload")
                : effectiveRoot;

        if (!payloadNode.isObject()) {
            throw new IllegalArgumentException("Webhook payload must be a JSON object");
        }

        String sourceEventType = SourceIdentifierParser.extractWebhookEventType(effectiveMeta, payloadNode);
        if (sourceEventType == null) {
            throw new IllegalArgumentException("Webhook payload is missing an event type");
        }

        ExtractedPharmacyIdentifiers suppliedPharmacy = SourceIdentifierParser.extractWebhookPharmacy(payloadNode);
        PharmacyResolution pharmacyResolution = resolveAndVerifyPharmacy(config, suppliedPharmacy);

        ConfiguredPharmacy matchedPharmacy = pharmacyResolution instanceof PharmacyResolution.Matched matched
                ? matched.pharmacy()
                : null;

        long archiveId = archived != null
                ? archived.id()
                : archiveRawPayload(
                tenantId,
                matchedPharmacy == null ? null : matchedPharmacy.id(),
                matchedPharmacy == null ? null : matchedPharmacy.pharmacyKey(),
                config.sourceSystem(),
                sourceEventType,
                effectiveMessageId,
                sqsMessageBody
        );

        IdentityProvenance provenance = IdentityProvenance.forWebhook(
                "message:" + effectiveMessageId,
                matchedPharmacy == null ? null : matchedPharmacy.id(),
                archiveId
        );

        if (pharmacyResolution instanceof PharmacyResolution.Rejected rejected) {
            long reviewId = patientService.recordReview(
                    tenantId, config.sourceSystem(), null, rejected.reason(), null, null, null, provenance);
            log.warn("Quarantined processed webhook message {} for tenant {} ({})",
                    effectiveMessageId, tenantId, rejected.reason());
            return new ProcessingOutcome.Quarantined(tenantId, archiveId, reviewId, rejected.reason());
        }

        String effectivePharmacyKey = matchedPharmacy != null ? matchedPharmacy.pharmacyKey() : config.pharmacyKey();
        String issuingScope = config.resolveIssuingScope(effectivePharmacyKey);
        if (issuingScope == null) {
            long reviewId = patientService.recordReview(
                    tenantId, config.sourceSystem(), null, IdentityReviewReason.AMBIGUOUS_ISSUING_SCOPE,
                    null, null, null, provenance);
            log.warn("Quarantined processed webhook message {} for tenant {} (AMBIGUOUS_ISSUING_SCOPE)",
                    effectiveMessageId, tenantId);
            return new ProcessingOutcome.Quarantined(
                    tenantId, archiveId, reviewId, IdentityReviewReason.AMBIGUOUS_ISSUING_SCOPE);
        }

        ParsedIdentifier patientNoParsed = SourceIdentifierParser.extractWebhookPatientNumber(payloadNode, sourceEventType);
        PatientResolutionResult patientResult = patientService.resolvePatientNumber(
                tenantId,
                config.sourceSystem(),
                issuingScope,
                config.storeEncryptedPatientId(),
                patientNoParsed,
                provenance
        );

        Long internalPatientId = null;
        Long reviewId = null;
        boolean needsReview = false;

        if (patientResult instanceof PatientResolutionResult.Resolved resolved) {
            internalPatientId = resolved.patientId();
        } else if (patientResult instanceof PatientResolutionResult.NeedsReview review) {
            reviewId = review.reviewId();
            needsReview = true;
        }

        Long sourceRxReferenceId = null;
        String prescriptionToken = null;
        String fillToken = null;

        ParsedIdentifier rxNoParsed = SourceIdentifierParser.fromJsonNode(payloadNode.get("RxNo"));
        ParsedIdentifier refillNoParsed = SourceIdentifierParser.fromJsonNode(payloadNode.get("RefillNo"));
        boolean hasRxFields = !(rxNoParsed instanceof ParsedIdentifier.Missing
                && refillNoParsed instanceof ParsedIdentifier.Missing);

        if (hasRxFields) {
            if (matchedPharmacy == null) {
                reviewId = patientService.recordReview(
                        tenantId, config.sourceSystem(), issuingScope, IdentityReviewReason.PHARMACY_IDENTIFIER_MISMATCH,
                        null, internalPatientId, null, provenance);
                needsReview = true;
            } else {
                RxFillResolutionResult rxResult = sourceRxService.resolveFillReference(
                        tenantId,
                        matchedPharmacy.id(),
                        matchedPharmacy.sourcePharmacyId() != null ? matchedPharmacy.sourcePharmacyId() : matchedPharmacy.pharmacyKey(),
                        config.sourceSystem(),
                        issuingScope,
                        rxNoParsed,
                        refillNoParsed,
                        needsReview ? null : internalPatientId,
                        provenance
                );
                if (rxResult instanceof RxFillResolutionResult.Linked linked) {
                    sourceRxReferenceId = linked.sourceRxReferenceId();
                    prescriptionToken = linked.prescriptionReferenceToken();
                    fillToken = linked.fillReferenceToken();
                } else if (rxResult instanceof RxFillResolutionResult.NeedsReview rxReview) {
                    reviewId = rxReview.reviewId();
                    needsReview = true;
                }
            }
        }

        MinimizedWebhookEnvelope envelope = buildMinimizedEnvelope(
                effectiveMessageId,
                effectiveMeta,
                payloadNode,
                config,
                matchedPharmacy,
                archiveId,
                sourceEventType,
                sourceRxReferenceId,
                needsReview ? null : internalPatientId,
                prescriptionToken,
                fillToken,
                needsReview
        );

        List<PaymentObservation> payments = extractPayments(payloadNode, envelope);
        CanonicalWriteResult writeResult = canonicalWriter.writeCanonicalEvent(envelope, payments);
        log.info("Consumed processed webhook message {} for tenant {} (event={}, duplicate={}, quality={})",
                effectiveMessageId, tenantId, envelope.canonicalEventType(),
                writeResult.duplicate(), envelope.dataQualityStatus());

        return new ProcessingOutcome.Ingested(
                tenantId,
                archiveId,
                envelope.internalPatientId(),
                writeResult,
                reviewId
        );
    }

    /** Sets PostgreSQL's transaction-local app.tenant_id so FORCE ROW LEVEL SECURITY scopes all queries. */
    private void setTransactionTenantContext(long tenantId) {
        jdbc.queryForObject(
                "select set_config('app.tenant_id', ?, true)",
                String.class,
                Long.toString(tenantId)
        );
    }

    /** Loads the full raw JSON archived by the Processor Lambda in restricted.raw_payload_archive. */
    private ArchivedRawPayload findArchivedPayload(long tenantId, String messageId) {
        List<ArchivedRawPayload> rows = jdbc.query(
                """
                select id, raw_payload::text as raw_json
                from restricted.raw_payload_archive
                where tenant_id = ? and message_id = ?
                order by id
                limit 1
                """,
                (rs, rowNum) -> new ArchivedRawPayload(rs.getLong("id"), rs.getString("raw_json")),
                tenantId,
                messageId
        );
        return rows.isEmpty() ? null : rows.getFirst();
    }

    /**
     * Fallback archive path when consuming directly without a prior Processor Lambda archive.
     * Idempotently inserts into restricted.raw_payload_archive under a per-hash advisory lock.
     */
    private long archiveRawPayload(
            long tenantId,
            Long pharmacyId,
            String sourcePharmacyId,
            String sourceSystem,
            String sourceEventType,
            String messageId,
            String rawJson
    ) {
        byte[] utf8 = rawJson.getBytes(StandardCharsets.UTF_8);
        String sha256 = sha256Hex(utf8);

        int tenantLockKey = Long.hashCode(tenantId);
        int archiveLockKey = Objects.hash("v2_raw_payload_archive", sourceSystem, sha256);
        jdbc.queryForObject("select pg_advisory_xact_lock(?, ?)", Object.class, tenantLockKey, archiveLockKey);

        List<Long> existingByMessage = jdbc.queryForList(
                "select id from restricted.raw_payload_archive where tenant_id = ? and message_id = ?",
                Long.class,
                tenantId,
                messageId
        );
        if (!existingByMessage.isEmpty()) {
            return existingByMessage.getFirst();
        }

        List<Long> existingByHash = jdbc.queryForList(
                """
                select id from restricted.raw_payload_archive
                where tenant_id = ? and source_system = ? and raw_payload_sha256 = ?
                """,
                Long.class,
                tenantId,
                sourceSystem,
                sha256
        );
        if (!existingByHash.isEmpty()) {
            return existingByHash.getFirst();
        }

        List<Long> inserted = jdbc.queryForList(
                """
                insert into restricted.raw_payload_archive (
                    tenant_id, pharmacy_id, message_id, source_pharmacy_id,
                    source_system, source_event_type, raw_payload, raw_payload_sha256, payload_size_bytes
                )
                values (?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?)
                on conflict do nothing
                returning id
                """,
                Long.class,
                tenantId,
                pharmacyId,
                messageId,
                sourcePharmacyId,
                sourceSystem,
                sourceEventType,
                rawJson,
                sha256,
                utf8.length
        );
        if (!inserted.isEmpty()) {
            return inserted.getFirst();
        }

        Long existingId = jdbc.queryForObject(
                """
                select id from restricted.raw_payload_archive
                where tenant_id = ?
                  and (message_id = ? or (source_system = ? and raw_payload_sha256 = ?))
                order by id
                limit 1
                """,
                Long.class,
                tenantId,
                messageId,
                sourceSystem,
                sha256
        );
        return Objects.requireNonNull(existingId, "Failed to archive raw webhook payload");
    }

    /**
     * Resolves the target pharmacy from trusted integration config and verifies any supplied
     * Pharmacy.NPINo, NABP/NCPDP, or PharmacyId against app.pharmacy. Rejects mismatches to review
     * instead of silently attributing data to the wrong store.
     */
    private PharmacyResolution resolveAndVerifyPharmacy(
            SourceIntegrationConfig config,
            ExtractedPharmacyIdentifiers supplied
    ) {
        if (config.pharmacyKey() != null) {
            List<ConfiguredPharmacy> configuredRows = jdbc.query(
                    """
                    select id, pharmacy_key, source_pharmacy_id, npi, ncpdp, time_zone
                    from app.pharmacy
                    where tenant_id = ? and pharmacy_key = ? and status = 'active'
                    """,
                    (rs, rowNum) -> new ConfiguredPharmacy(
                            rs.getLong("id"),
                            rs.getString("pharmacy_key"),
                            rs.getString("source_pharmacy_id"),
                            rs.getString("npi"),
                            rs.getString("ncpdp"),
                            rs.getString("time_zone")
                    ),
                    config.tenantId(),
                    config.pharmacyKey()
            );
            if (configuredRows.isEmpty()) {
                return new PharmacyResolution.Rejected(IdentityReviewReason.PHARMACY_IDENTIFIER_MISMATCH);
            }

            ConfiguredPharmacy pharmacy = configuredRows.getFirst();
            if (supplied.pharmacyObjectPresent() && !supplied.hasAnyIdentifier()) {
                return new PharmacyResolution.Rejected(IdentityReviewReason.PHARMACY_IDENTIFIER_MISMATCH);
            }
            if (supplied.npi() != null && !Objects.equals(supplied.npi(), pharmacy.npi())) {
                return new PharmacyResolution.Rejected(IdentityReviewReason.PHARMACY_IDENTIFIER_MISMATCH);
            }
            if (supplied.nabp() != null && !Objects.equals(supplied.nabp(), pharmacy.ncpdp())) {
                return new PharmacyResolution.Rejected(IdentityReviewReason.PHARMACY_IDENTIFIER_MISMATCH);
            }
            if (supplied.sourcePharmacyId() != null
                    && pharmacy.sourcePharmacyId() != null
                    && !Objects.equals(supplied.sourcePharmacyId(), pharmacy.sourcePharmacyId())
                    && !Objects.equals(supplied.sourcePharmacyId(), pharmacy.pharmacyKey())) {
                return new PharmacyResolution.Rejected(IdentityReviewReason.PHARMACY_IDENTIFIER_MISMATCH);
            }
            return new PharmacyResolution.Matched(pharmacy);
        }

        if (!supplied.pharmacyObjectPresent()) {
            if (config.patientNumberingScope() == PatientNumberingScope.INSTALLATION) {
                return new PharmacyResolution.NotRequired();
            }
            return new PharmacyResolution.Rejected(IdentityReviewReason.AMBIGUOUS_ISSUING_SCOPE);
        }

        if (!supplied.hasAnyIdentifier()) {
            return new PharmacyResolution.Rejected(IdentityReviewReason.PHARMACY_IDENTIFIER_MISMATCH);
        }

        List<ConfiguredPharmacy> activePharmacies = jdbc.query(
                """
                select id, pharmacy_key, source_pharmacy_id, npi, ncpdp, time_zone
                from app.pharmacy
                where tenant_id = ? and status = 'active'
                order by id
                """,
                (rs, rowNum) -> new ConfiguredPharmacy(
                        rs.getLong("id"),
                        rs.getString("pharmacy_key"),
                        rs.getString("source_pharmacy_id"),
                        rs.getString("npi"),
                        rs.getString("ncpdp"),
                        rs.getString("time_zone")
                ),
                config.tenantId()
        );

        List<ConfiguredPharmacy> matching = new ArrayList<>();
        for (ConfiguredPharmacy candidate : activePharmacies) {
            if (supplied.npi() != null && !Objects.equals(supplied.npi(), candidate.npi())) {
                continue;
            }
            if (supplied.nabp() != null && !Objects.equals(supplied.nabp(), candidate.ncpdp())) {
                continue;
            }
            if (supplied.sourcePharmacyId() != null
                    && !Objects.equals(supplied.sourcePharmacyId(), candidate.sourcePharmacyId())
                    && !Objects.equals(supplied.sourcePharmacyId(), candidate.pharmacyKey())) {
                continue;
            }
            matching.add(candidate);
        }

        if (matching.size() != 1) {
            return new PharmacyResolution.Rejected(IdentityReviewReason.PHARMACY_IDENTIFIER_MISMATCH);
        }
        return new PharmacyResolution.Matched(matching.getFirst());
    }

    /**
     * Builds the PHI-free canonical envelope passed to {@link V2CanonicalWebhookWriter}.
     * Keeps only safe operational fields, internal patient_id, and opaque Rx/fill tokens.
     */
    private MinimizedWebhookEnvelope buildMinimizedEnvelope(
            String messageId,
            JsonNode metaNode,
            JsonNode payloadNode,
            SourceIntegrationConfig config,
            ConfiguredPharmacy matchedPharmacy,
            long archiveId,
            String sourceEventType,
            Long sourceRxReferenceId,
            Long internalPatientId,
            String prescriptionToken,
            String fillToken,
            boolean needsReview
    ) {
        Instant receivedAt = extractReceivedAt(metaNode);
        ZoneId pharmacyZone = resolveZoneOrUtc(matchedPharmacy == null ? null : matchedPharmacy.timeZone());
        Boolean pickedUpFlag = parseYesNoFlag(payloadNode.get("PickedUp"));
        Instant datePickedUp = parsePickupTimestamp(
                payloadNode.get("DatePicked"), payloadNode.get("TimePicked"), pickedUpFlag, receivedAt, pharmacyZone);
        String canonicalEventType = mapCanonicalEventType(sourceEventType, pickedUpFlag, datePickedUp);

        String requestId = metaNode != null && metaNode.hasNonNull("requestId")
                ? metaNode.get("requestId").asText()
                : UUID.randomUUID().toString();

        JsonNode drugNode = payloadNode.path("Drug");
        JsonNode erxDrugNode = payloadNode.path("ERxDetails").path("PrescriptionDetails");
        String drugNdc = cleanText(drugNode.get("NDC"));
        if (drugNdc == null) {
            drugNdc = cleanText(erxDrugNode.get("DrgProductCode"));
        }
        String drugName = cleanText(drugNode.get("DrugName"));
        if (drugName == null) {
            drugName = cleanText(erxDrugNode.get("DRGNAME"));
        }

        String prescriberNpi = cleanText(payloadNode.path("Prescriber").get("NPINo"));
        if (prescriberNpi == null) {
            prescriberNpi = cleanText(payloadNode.path("ERxDetails").path("PrescriberDetails").get("PresNPI"));
        }

        Integer daysSupply = parseInteger(payloadNode.get("DaysSupply"));
        if (daysSupply == null) {
            daysSupply = parseInteger(erxDrugNode.get("DrgDaysSupply"));
        }

        return new MinimizedWebhookEnvelope(
                messageId,
                messageId,
                requestId,
                config.tenantId(),
                matchedPharmacy == null ? null : matchedPharmacy.id(),
                matchedPharmacy == null ? null : matchedPharmacy.pharmacyKey(),
                config.sourceSystem(),
                sourceEventType,
                canonicalEventType,
                receivedAt,
                archiveId,
                sourceRxReferenceId,
                internalPatientId,
                prescriptionToken,
                fillToken,
                parsePrimeRxTimestamp(payloadNode.get("DateOrdered"), pharmacyZone),
                parsePrimeRxTimestamp(payloadNode.get("DateFilled"), pharmacyZone),
                datePickedUp,
                pickedUpFlag,
                daysSupply,
                parseInteger(payloadNode.get("AuthRefills")),
                parseDecimal(payloadNode.get("QtyOrdered")),
                parseDecimal(payloadNode.get("QtyDispensed")),
                parseDecimal(payloadNode.get("QtyRemaining")),
                cleanText(payloadNode.get("Status")),
                cleanText(payloadNode.get("BillType")),
                cleanText(payloadNode.get("DeliveryMethod")),
                parseYesNoFlag(payloadNode.get("LabelPrinted")),
                parseYesNoFlag(payloadNode.get("PharmVerificationDone")),
                parseYesNoFlag(payloadNode.get("CopayPaid")),
                drugNdc,
                drugName,
                cleanText(drugNode.get("Form")),
                cleanText(drugNode.get("ManufacturerName")),
                prescriberNpi,
                parseDecimal(payloadNode.get("TotalRxAmount")),
                needsReview ? "needs_review" : "valid"
        );
    }

    /** Extracts meta.integrationKey (or legacy meta.source) to look up tenant integration config. */
    private String resolveIntegrationKey(JsonNode metaNode) {
        if (metaNode != null) {
            String integrationKey = cleanText(metaNode.get("integrationKey"));
            if (integrationKey != null) {
                return integrationKey;
            }
            String source = cleanText(metaNode.get("source"));
            if (source != null) {
                return source;
            }
        }
        throw new IllegalArgumentException("Processed webhook message is missing meta.integrationKey or meta.source");
    }

    /** Picks the stable archive lookup key: meta.messageId (from Processor), meta.requestId, or SQS ID. */
    private String resolveEffectiveMessageId(JsonNode metaNode, String sqsMessageId) {
        if (metaNode != null) {
            String metaMessageId = cleanText(metaNode.get("messageId"));
            if (metaMessageId != null) {
                return metaMessageId;
            }
            String metaRequestId = cleanText(metaNode.get("requestId"));
            if (metaRequestId != null) {
                return metaRequestId;
            }
        }
        return sqsMessageId.strip();
    }

    /** Parses JSON while catching Jackson errors so raw payload text is never leaked into logs. */
    private JsonNode parseJsonSafely(String rawJson, String messageId) {
        if (rawJson == null || rawJson.isBlank()) {
            throw new IllegalArgumentException("Empty webhook JSON body");
        }
        try {
            return objectMapper.readTree(rawJson);
        } catch (JsonProcessingException malformed) {
            log.warn("Malformed webhook JSON for message {} ({})", messageId, malformed.getClass().getSimpleName());
            throw new IllegalArgumentException("Malformed webhook JSON");
        }
    }

    /** Maps vendor-specific PrimeRx event names into normalized AnalyticalRx canonical event types. */
    private static String mapCanonicalEventType(String sourceEventType, Boolean pickedUpFlag, Instant datePickedUp) {
        return switch (sourceEventType) {
            case "PatientCreated" -> "patient_created";
            case "PatientInfoUpdated" -> "patient_updated";
            case "RxSaved" -> "prescription_saved";
            case "RxFiled" -> "prescription_filed";
            case "RxBilled" -> "claim_billed";
            case "RxReversed" -> "claim_reversed";
            case "RxTransmissionRejected" -> "claim_rejected";
            case "RxDelivery" -> "fulfillment_delivery";
            case "RxShipped" -> "fulfillment_shipped";
            case "RxPickedUp" -> "fulfillment_picked_up";
            case "LabelPrinted" -> "label_printed";
            case "DPVDone" -> "drug_pick_verification_done";
            case "RphVDone" -> "rph_verification_done";
            case "ERxReceived" -> "erx_received";
            case "RxDeleted" -> "prescription_deleted";
            case "WorkflowTransition" -> Boolean.TRUE.equals(pickedUpFlag) && datePickedUp != null
                    ? "fulfillment_picked_up"
                    : "workflow_transition";
            default -> "unknown";
        };
    }

    /** Parses meta.receivedAt as an ISO-8601 Instant, falling back to Instant.now() if missing/invalid. */
    private static Instant extractReceivedAt(JsonNode metaNode) {
        if (metaNode != null && metaNode.hasNonNull("receivedAt")) {
            String raw = metaNode.get("receivedAt").asText().strip();
            if (!raw.isEmpty()) {
                try {
                    return Instant.parse(raw);
                } catch (DateTimeParseException ignored) {
                }
            }
        }
        return Instant.now();
    }

    /** Resolves an IANA time zone ID, defaulting safely to UTC if blank or unrecognized. */
    private static ZoneId resolveZoneOrUtc(String timeZone) {
        if (timeZone == null || timeZone.isBlank()) {
            return ZoneOffset.UTC;
        }
        try {
            return ZoneId.of(timeZone.strip());
        } catch (Exception invalidZone) {
            return ZoneOffset.UTC;
        }
    }

    /** Parses ISO-8601, PrimeRx "MM/dd/yyyy hh:mm:ss a", or "MM/dd/yyyy" timestamps in the pharmacy zone. */
    private static Instant parsePrimeRxTimestamp(JsonNode node, ZoneId zone) {
        String text = cleanText(node);
        if (text == null) {
            return null;
        }
        try {
            return Instant.parse(text);
        } catch (DateTimeParseException ignored) {
        }
        try {
            return LocalDateTime.parse(text, PRIMERX_DATETIME_SECONDS).atZone(zone).toInstant();
        } catch (DateTimeParseException ignored) {
        }
        try {
            return LocalDate.parse(text, PRIMERX_DATE_ONLY).atStartOfDay(zone).toInstant();
        } catch (DateTimeParseException ignored) {
            return null;
        }
    }

    /** Combines DatePicked + TimePicked into an Instant when PickedUp is true, else returns null. */
    private static Instant parsePickupTimestamp(
            JsonNode datePickedNode,
            JsonNode timePickedNode,
            Boolean pickedUpFlag,
            Instant receivedAt,
            ZoneId zone
    ) {
        if (!Boolean.TRUE.equals(pickedUpFlag)) {
            return null;
        }
        String datePickedText = cleanText(datePickedNode);
        if (datePickedText == null) {
            return receivedAt;
        }
        Instant fullTimestamp = parsePrimeRxTimestamp(datePickedNode, zone);
        String timePickedText = cleanText(timePickedNode);
        if (timePickedText != null && datePickedText.length() == 10 && datePickedText.contains("/")) {
            try {
                LocalDate date = LocalDate.parse(datePickedText, PRIMERX_DATE_ONLY);
                LocalTime time = parseLocalTime(timePickedText);
                if (time != null) {
                    return LocalDateTime.of(date, time).atZone(zone).toInstant();
                }
            } catch (DateTimeParseException ignored) {
            }
        }
        return fullTimestamp != null ? fullTimestamp : receivedAt;
    }

    /** Parses 12-hour PrimeRx time strings with or without seconds ("01:15:00 PM" or "01:15 PM"). */
    private static LocalTime parseLocalTime(String text) {
        try {
            return LocalTime.parse(text.toUpperCase(Locale.ROOT), PRIMERX_TIME_SECONDS);
        } catch (DateTimeParseException ignored) {
        }
        try {
            return LocalTime.parse(text.toUpperCase(Locale.ROOT), PRIMERX_TIME_MINUTES);
        } catch (DateTimeParseException ignored) {
            return null;
        }
    }

    /** Interprets PrimeRx "Y"/"N" and JSON boolean strings into a nullable Boolean. */
    private static Boolean parseYesNoFlag(JsonNode node) {
        String text = cleanText(node);
        if (text == null) {
            return null;
        }
        if ("Y".equalsIgnoreCase(text) || "true".equalsIgnoreCase(text)) {
            return Boolean.TRUE;
        }
        if ("N".equalsIgnoreCase(text) || "false".equalsIgnoreCase(text)) {
            return Boolean.FALSE;
        }
        return null;
    }

    /** Parses an integer from either a JSON number or numeric string, returning null if invalid. */
    private static Integer parseInteger(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.isIntegralNumber()) {
            return node.intValue();
        }
        String text = cleanText(node);
        if (text == null) {
            return null;
        }
        try {
            return Integer.valueOf(text);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    /** Parses a BigDecimal from either a JSON number or numeric string, returning null if invalid. */
    private static BigDecimal parseDecimal(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.isNumber()) {
            return node.decimalValue();
        }
        String text = cleanText(node);
        if (text == null) {
            return null;
        }
        try {
            return new BigDecimal(text);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    /**
     * Extracts insurance and patient payment rows from payload.RxPayRecords (or synthesizes a cash
     * payment observation when BillType indicates CASH and RxPayRecords is absent).
     */
    private List<PaymentObservation> extractPayments(JsonNode payloadNode, MinimizedWebhookEnvelope envelope) {
        List<PaymentObservation> results = new ArrayList<>();
        JsonNode payRecords = payloadNode.get("RxPayRecords");
        if (payRecords != null && payRecords.isArray() && !payRecords.isEmpty()) {
            int seqIndex = 0;
            for (JsonNode rec : payRecords) {
                if (!rec.isObject()) {
                    continue;
                }
                seqIndex++;
                String payerName = firstCleanText(rec, "InsuranceName", "PayerName", "PlanName", "InsName");
                String payerBin = firstCleanText(rec, "BIN", "PayerBIN", "BinNo");
                String payerPcn = firstCleanText(rec, "PCN", "PayerPCN", "PcnNo");
                BigDecimal billed = firstDecimal(rec, "BilledAmount", "AmountBilled", "TotalAmount");
                BigDecimal paid = firstDecimal(rec, "PaidAmount", "InsPaid", "AmountPaid");
                BigDecimal patResp = firstDecimal(rec, "PatientPay", "PatPay", "PatientResponsibility");
                BigDecimal copay = firstDecimal(rec, "Copay", "CopayPaid", "CopayAmount");
                String status = firstCleanText(rec, "Status", "PaymentStatus", "ClaimStatus");

                boolean hasPayer = payerName != null || payerBin != null || payerPcn != null;
                String paymentType = hasPayer ? "insurance" : "patient_pay";
                String sequence = hasPayer
                        ? (seqIndex == 1 ? "primary" : seqIndex == 2 ? "secondary" : "tertiary")
                        : "patient";

                results.add(new PaymentObservation(
                        paymentType, sequence, payerName, payerBin, payerPcn,
                        billed, paid, patResp, copay, status
                ));
            }
            return results;
        }

        // Cash fallback when RxPayRecords is absent/empty on a billed cash fill.
        if (envelope.totalAmount() != null && envelope.billType() != null
                && envelope.billType().toUpperCase(Locale.ROOT).contains("CASH")) {
            results.add(new PaymentObservation(
                    "cash", "cash", null, null, null,
                    envelope.totalAmount(), envelope.totalAmount(), envelope.totalAmount(), null,
                    envelope.rxStatus()
            ));
        }
        return results;
    }

    /** Returns the first non-blank text value among the given candidate JSON field names. */
    private static String firstCleanText(JsonNode node, String... fields) {
        for (String field : fields) {
            String val = cleanText(node.get(field));
            if (val != null) {
                return val;
            }
        }
        return null;
    }

    /** Returns the first parseable decimal value among the given candidate JSON field names. */
    private static BigDecimal firstDecimal(JsonNode node, String... fields) {
        for (String field : fields) {
            BigDecimal val = parseDecimal(node.get(field));
            if (val != null) {
                return val;
            }
        }
        return null;
    }

    /** Trims a scalar JSON value and returns null if missing or blank. */
    private static String cleanText(JsonNode node) {
        if (node == null || node.isNull() || !node.isValueNode()) {
            return null;
        }
        String stripped = node.asText().strip();
        return stripped.isEmpty() ? null : stripped;
    }

    /** Computes a lowercase hex SHA-256 hash of raw UTF-8 payload bytes for archive deduplication. */
    private static String sha256Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 unavailable", error);
        }
    }
}
