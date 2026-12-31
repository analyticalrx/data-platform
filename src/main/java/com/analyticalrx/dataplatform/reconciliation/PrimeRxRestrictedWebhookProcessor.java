package com.analyticalrx.dataplatform.reconciliation;

import com.analyticalrx.dataplatform.auth.access.TenantSchemaResolver;
import com.analyticalrx.dataplatform.identity.IdentityProvenance;
import com.analyticalrx.dataplatform.identity.IdentityReviewReason;
import com.analyticalrx.dataplatform.identity.PatientIdentityResolver;
import com.analyticalrx.dataplatform.identity.PatientNumberingScope;
import com.analyticalrx.dataplatform.identity.PatientResolutionResult;
import com.analyticalrx.dataplatform.identity.SourceIdentifierParser;
import com.analyticalrx.dataplatform.identity.SourceIdentifierParser.ExtractedPharmacyIdentifiers;
import com.analyticalrx.dataplatform.identity.SourceIdentifierParser.ParsedIdentifier;
import com.analyticalrx.dataplatform.identity.SourceIntegrationConfig;
import com.analyticalrx.dataplatform.identity.SourceIntegrationConfigRepository;
import com.analyticalrx.dataplatform.identity.SourceRxReferenceResolver;
import com.analyticalrx.dataplatform.identity.SourceRxReferenceResolver.RxFillResolutionResult;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
 * Restricted PrimeRx webhook boundary: validates trusted integration and pharmacy identifiers,
 * archives raw JSON, resolves internal patient and source_rx_reference identities before PHI
 * removal, and emits a PHI-free MinimizedWebhookEnvelope for downstream processing.
 */
@Service
public class PrimeRxRestrictedWebhookProcessor {

    private static final Logger log = LoggerFactory.getLogger(PrimeRxRestrictedWebhookProcessor.class);

    private static final DateTimeFormatter PRIMERX_DATETIME_SECONDS =
            DateTimeFormatter.ofPattern("MM/dd/uuuu hh:mm:ss a", Locale.ROOT);
    private static final DateTimeFormatter PRIMERX_DATE_ONLY =
            DateTimeFormatter.ofPattern("MM/dd/uuuu", Locale.ROOT);
    private static final DateTimeFormatter PRIMERX_TIME_SECONDS =
            DateTimeFormatter.ofPattern("hh:mm:ss a", Locale.ROOT);
    private static final DateTimeFormatter PRIMERX_TIME_MINUTES =
            DateTimeFormatter.ofPattern("hh:mm a", Locale.ROOT);

    public sealed interface RestrictedWebhookOutcome
            permits RestrictedWebhookOutcome.ReadyForCanonicalWrite, RestrictedWebhookOutcome.QuarantinedForReview {

        record ReadyForCanonicalWrite(
                MinimizedWebhookEnvelope envelope,
                String serializedMinimizedJson,
                Long reviewId
        ) implements RestrictedWebhookOutcome {
        }

        record QuarantinedForReview(
                long tenantId,
                long rawPayloadArchiveId,
                long reviewId,
                IdentityReviewReason reason
        ) implements RestrictedWebhookOutcome {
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
    private final TenantSchemaResolver tenantSchemas;
    private final SourceIntegrationConfigRepository integrationConfigs;
    private final PatientIdentityResolver patientResolver;
    private final SourceRxReferenceResolver sourceRxResolver;
    private final ObjectMapper objectMapper;

    public PrimeRxRestrictedWebhookProcessor(
            JdbcTemplate jdbc,
            TenantSchemaResolver tenantSchemas,
            SourceIntegrationConfigRepository integrationConfigs,
            PatientIdentityResolver patientResolver,
            SourceRxReferenceResolver sourceRxResolver,
            ObjectMapper objectMapper
    ) {
        this.jdbc = jdbc;
        this.tenantSchemas = tenantSchemas;
        this.integrationConfigs = integrationConfigs;
        this.patientResolver = patientResolver;
        this.sourceRxResolver = sourceRxResolver;
        this.objectMapper = objectMapper;
    }

    @Transactional(propagation = Propagation.REQUIRED)
    public RestrictedWebhookOutcome processRestrictedWebhook(
            String trustedIntegrationKey,
            String messageId,
            String rawWebhookOrEnvelopeJson
    ) {
        if (messageId == null || messageId.isBlank()) {
            throw new IllegalArgumentException("messageId is required");
        }
        String normalizedMessageId = messageId.strip();

        SourceIntegrationConfig config = integrationConfigs.findActiveByIntegrationKey(trustedIntegrationKey)
                .orElseThrow(() -> new IllegalArgumentException("Unknown or inactive webhook integration key"));

        JsonNode rootNode = parseJsonSafely(rawWebhookOrEnvelopeJson, normalizedMessageId);
        JsonNode metaNode = rootNode.has("payload") && rootNode.has("meta") ? rootNode.get("meta") : null;
        JsonNode payloadNode = rootNode.has("payload") && rootNode.get("payload").isObject()
                ? rootNode.get("payload")
                : rootNode;

        if (!payloadNode.isObject()) {
            throw new IllegalArgumentException("Webhook payload must be a JSON object");
        }

        String sourceEventType = SourceIdentifierParser.extractWebhookEventType(metaNode, payloadNode);
        if (sourceEventType == null) {
            throw new IllegalArgumentException("Webhook payload is missing an event type");
        }

        long tenantId = config.tenantId();
        String schema = tenantSchemas.findActiveSchemaName(tenantId);
        ExtractedPharmacyIdentifiers suppliedPharmacy = SourceIdentifierParser.extractWebhookPharmacy(payloadNode);
        PharmacyResolution pharmacyResolution = resolveAndVerifyPharmacy(schema, config, suppliedPharmacy);

        ConfiguredPharmacy matchedPharmacy = pharmacyResolution instanceof PharmacyResolution.Matched matched
                ? matched.pharmacy()
                : null;
        String sourcePharmacyIdForArchive = matchedPharmacy != null
                ? matchedPharmacy.pharmacyKey()
                : null;

        long archiveId = archiveRawPayload(
                schema,
                tenantId,
                matchedPharmacy == null ? null : matchedPharmacy.id(),
                sourcePharmacyIdForArchive,
                config.sourceSystem(),
                sourceEventType,
                normalizedMessageId,
                rawWebhookOrEnvelopeJson
        );

        IdentityProvenance provenance = IdentityProvenance.forWebhook(
                "message:" + normalizedMessageId,
                matchedPharmacy == null ? null : matchedPharmacy.id(),
                archiveId
        );

        if (pharmacyResolution instanceof PharmacyResolution.Rejected rejected) {
            long reviewId = patientResolver.recordReview(
                    tenantId, config.sourceSystem(), null, rejected.reason(), null, null, null, provenance);
            log.warn("Quarantined webhook message {} for tenant {} ({})",
                    normalizedMessageId, tenantId, rejected.reason());
            return new RestrictedWebhookOutcome.QuarantinedForReview(tenantId, archiveId, reviewId, rejected.reason());
        }

        String effectivePharmacyKey = matchedPharmacy != null ? matchedPharmacy.pharmacyKey() : config.pharmacyKey();
        String issuingScope = config.resolveIssuingScope(effectivePharmacyKey);
        if (issuingScope == null) {
            long reviewId = patientResolver.recordReview(
                    tenantId, config.sourceSystem(), null, IdentityReviewReason.AMBIGUOUS_ISSUING_SCOPE,
                    null, null, null, provenance);
            log.warn("Quarantined webhook message {} for tenant {} (AMBIGUOUS_ISSUING_SCOPE)",
                    normalizedMessageId, tenantId);
            return new RestrictedWebhookOutcome.QuarantinedForReview(
                    tenantId, archiveId, reviewId, IdentityReviewReason.AMBIGUOUS_ISSUING_SCOPE);
        }

        ParsedIdentifier patientNoParsed = SourceIdentifierParser.extractWebhookPatientNumber(payloadNode, sourceEventType);
        PatientResolutionResult patientResult = patientResolver.resolvePatientNumber(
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
                reviewId = patientResolver.recordReview(
                        tenantId, config.sourceSystem(), issuingScope, IdentityReviewReason.PHARMACY_IDENTIFIER_MISMATCH,
                        null, internalPatientId, null, provenance);
                needsReview = true;
            } else {
                RxFillResolutionResult rxResult = sourceRxResolver.resolveFillReference(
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

        MinimizedWebhookEnvelope minimized = new MinimizedWebhookEnvelope(
                normalizedMessageId,
                normalizedMessageId,
                requestId,
                tenantId,
                matchedPharmacy == null ? null : matchedPharmacy.id(),
                matchedPharmacy == null ? null : matchedPharmacy.pharmacyKey(),
                config.sourceSystem(),
                sourceEventType,
                canonicalEventType,
                receivedAt,
                archiveId,
                sourceRxReferenceId,
                needsReview ? null : internalPatientId,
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

        String serializedMinimizedJson = serializeMinimizedEnvelope(minimized);
        log.info("Processed restricted webhook message {} for tenant {} (event={}, quality={})",
                normalizedMessageId, tenantId, canonicalEventType, minimized.dataQualityStatus());

        return new RestrictedWebhookOutcome.ReadyForCanonicalWrite(minimized, serializedMinimizedJson, reviewId);
    }

    private PharmacyResolution resolveAndVerifyPharmacy(
            String schema,
            SourceIntegrationConfig config,
            ExtractedPharmacyIdentifiers supplied
    ) {
        if (config.pharmacyKey() != null) {
            List<ConfiguredPharmacy> configuredRows = jdbc.query(
                    """
                    select id, pharmacy_key, source_pharmacy_id, npi, ncpdp, time_zone
                    from %s.pharmacy
                    where tenant_id = ? and pharmacy_key = ? and status = 'active'
                    """.formatted(schema),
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

        // Installation-wide endpoint (not pre-bound to a single pharmacy).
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
                from %s.pharmacy
                where tenant_id = ? and status = 'active'
                order by id
                """.formatted(schema),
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

    private long archiveRawPayload(
            String schema,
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
        int archiveLockKey = Objects.hash("raw_payload_archive", sourceSystem, sha256);
        jdbc.queryForObject("select pg_advisory_xact_lock(?, ?)", Object.class, tenantLockKey, archiveLockKey);

        List<Long> existingByMessage = jdbc.queryForList(
                "select id from %s.raw_payload_archive where message_id = ? and tenant_id = ?".formatted(schema),
                Long.class,
                messageId,
                tenantId
        );
        if (!existingByMessage.isEmpty()) {
            return existingByMessage.getFirst();
        }

        List<Long> existingByHash = jdbc.queryForList(
                """
                select id from %s.raw_payload_archive
                where tenant_id = ? and source_system = ? and raw_payload_sha256 = ?
                """.formatted(schema),
                Long.class,
                tenantId,
                sourceSystem,
                sha256
        );
        if (!existingByHash.isEmpty()) {
            return existingByHash.getFirst();
        }

        String insertSql = """
                insert into %s.raw_payload_archive (
                    message_id, tenant_id, pharmacy_id, source_pharmacy_id,
                    source_system, source_event_type, raw_payload, raw_payload_sha256, payload_size_bytes
                )
                values (?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?)
                on conflict do nothing
                returning id
                """.formatted(schema);

        List<Long> insertedIds = jdbc.queryForList(
                insertSql,
                Long.class,
                messageId,
                tenantId,
                pharmacyId,
                sourcePharmacyId,
                sourceSystem,
                sourceEventType,
                rawJson,
                sha256,
                utf8.length
        );
        if (!insertedIds.isEmpty()) {
            return insertedIds.getFirst();
        }

        Long existingId = jdbc.queryForObject(
                """
                select id from %s.raw_payload_archive
                where message_id = ?
                   or (tenant_id = ? and source_system = ? and raw_payload_sha256 = ?)
                order by id
                limit 1
                """.formatted(schema),
                Long.class,
                messageId,
                tenantId,
                sourceSystem,
                sha256
        );
        return Objects.requireNonNull(existingId, "Failed to archive raw webhook payload");
    }

    private JsonNode parseJsonSafely(String rawJson, String messageId) {
        if (rawJson == null || rawJson.isBlank()) {
            throw new IllegalArgumentException("Empty webhook JSON body");
        }
        try {
            return objectMapper.readTree(rawJson);
        } catch (JsonProcessingException malformed) {
            // Never log raw exception message from Jackson because it can echo source JSON snippets.
            log.warn("Malformed webhook JSON for message {} ({})", messageId, malformed.getClass().getSimpleName());
            throw new IllegalArgumentException("Malformed webhook JSON");
        }
    }

    private String serializeMinimizedEnvelope(MinimizedWebhookEnvelope envelope) {
        try {
            return objectMapper.writeValueAsString(envelope);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Could not serialize minimized webhook envelope", error);
        }
    }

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

    private static Instant extractReceivedAt(JsonNode metaNode) {
        if (metaNode != null && metaNode.hasNonNull("receivedAt")) {
            String raw = metaNode.get("receivedAt").asText().strip();
            if (!raw.isEmpty()) {
                try {
                    return Instant.parse(raw);
                } catch (DateTimeParseException ignored) {
                    // Fall back to current instant when vendor/receiver format is non-ISO.
                }
            }
        }
        return Instant.now();
    }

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

    private static String cleanText(JsonNode node) {
        if (node == null || node.isNull() || !node.isValueNode()) {
            return null;
        }
        String stripped = node.asText().strip();
        return stripped.isEmpty() ? null : stripped;
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 unavailable", error);
        }
    }
}
