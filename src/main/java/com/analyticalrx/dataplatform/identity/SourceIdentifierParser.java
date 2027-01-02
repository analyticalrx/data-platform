package com.analyticalrx.dataplatform.identity;

import com.fasterxml.jackson.databind.JsonNode;

import java.math.BigInteger;
import java.util.Set;

/**
 * Parses upstream PrimeRx identifiers at webhook and report boundaries while preserving
 * exact textual representation (including leading zeros).
 */
public final class SourceIdentifierParser {

    private static final int MAX_IDENTIFIER_LENGTH = 128;
    private static final Set<String> ROOT_PATIENT_NUMBER_EVENTS = Set.of(
            "PatientCreated",
            "PatientInfoUpdated"
    );

    private SourceIdentifierParser() {
    }

    public sealed interface ParsedIdentifier
            permits ParsedIdentifier.Present, ParsedIdentifier.Missing, ParsedIdentifier.InvalidFormat {

        record Present(String exactValue, String canonicalDigits) implements ParsedIdentifier {
            public boolean isAllDigits() {
                return canonicalDigits != null;
            }
        }

        record Missing() implements ParsedIdentifier {
        }

        record InvalidFormat(String reason) implements ParsedIdentifier {
        }
    }

    public record ExtractedPharmacyIdentifiers(
            boolean pharmacyObjectPresent,
            String npi,
            String nabp,
            String sourcePharmacyId
    ) {
        public boolean hasAnyIdentifier() {
            return npi != null || nabp != null || sourcePharmacyId != null;
        }
    }

    /**
     * Parses a JSON identifier node (integer or string) into a Present, Missing, or InvalidFormat
     * outcome without stripping leading zeros. Rejects negative integers and non-scalar JSON types.
     */
    public static ParsedIdentifier fromJsonNode(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return new ParsedIdentifier.Missing();
        }

        if (node.isIntegralNumber()) {
            BigInteger numericValue = node.bigIntegerValue();
            if (numericValue.signum() < 0) {
                return new ParsedIdentifier.InvalidFormat("negative_integer");
            }
            String exactText = numericValue.toString();
            return validateAndBuildPresent(exactText);
        }

        if (node.isTextual()) {
            return fromReportCell(node.asText());
        }

        return new ParsedIdentifier.InvalidFormat("unsupported_json_type_" + node.getNodeType().name().toLowerCase());
    }

    /**
     * Parses a text cell from a PrimeRx report export (such as PATIENTNO, RXNO, or NREFILL).
     * Trims surrounding whitespace while preserving leading zeros and rejecting control characters.
     */
    public static ParsedIdentifier fromReportCell(String rawCell) {
        if (rawCell == null) {
            return new ParsedIdentifier.Missing();
        }

        String trimmed = rawCell.strip();
        if (trimmed.isEmpty()) {
            return new ParsedIdentifier.Missing();
        }

        return validateAndBuildPresent(trimmed);
    }

    /**
     * Extracts the vendor patient number from a PrimeRx webhook payload.
     * PatientCreated / PatientInfoUpdated place PatientNo at the root, whereas prescription
     * webhooks place it under Patient.PatientNo.
     */
    public static ParsedIdentifier extractWebhookPatientNumber(JsonNode payload, String resolvedEventType) {
        if (payload == null || !payload.isObject()) {
            return new ParsedIdentifier.Missing();
        }

        if (resolvedEventType != null && ROOT_PATIENT_NUMBER_EVENTS.contains(resolvedEventType)) {
            JsonNode rootPatientNo = payload.get("PatientNo");
            if (rootPatientNo != null && !rootPatientNo.isNull()) {
                return fromJsonNode(rootPatientNo);
            }
        }

        JsonNode patientObject = payload.get("Patient");
        if (patientObject != null && patientObject.isObject()) {
            return fromJsonNode(patientObject.get("PatientNo"));
        }

        JsonNode fallbackRootPatientNo = payload.get("PatientNo");
        if (fallbackRootPatientNo != null && !fallbackRootPatientNo.isNull()) {
            return fromJsonNode(fallbackRootPatientNo);
        }

        return new ParsedIdentifier.Missing();
    }

    /**
     * Resolves the PrimeRx event type from payload.Event, falling back to ERxReceived when
     * payload.ERxDetails is present (PrimeRx omits root Event on ERx payloads), and finally
     * to meta.eventType when not "UNKNOWN".
     */
    public static String extractWebhookEventType(JsonNode envelopeMeta, JsonNode payload) {
        if (payload != null && payload.isObject()) {
            String payloadEvent = cleanOptionalText(payload.get("Event"));
            if (payloadEvent != null) {
                return payloadEvent;
            }
            JsonNode erxDetails = payload.get("ERxDetails");
            if (erxDetails != null && erxDetails.isObject()) {
                return "ERxReceived";
            }
        }

        if (envelopeMeta != null && envelopeMeta.isObject()) {
            String metaEvent = cleanOptionalText(envelopeMeta.get("eventType"));
            if (metaEvent != null && !"UNKNOWN".equalsIgnoreCase(metaEvent)) {
                return metaEvent;
            }
        }

        return null;
    }

    /**
     * Extracts pharmacy identifiers (NPINo/NPI, NABP/NCPDP, PharmacyId) from payload.Pharmacy
     * so ingestion can validate them against trusted integration configuration.
     */
    public static ExtractedPharmacyIdentifiers extractWebhookPharmacy(JsonNode payload) {
        if (payload == null || !payload.isObject()) {
            return new ExtractedPharmacyIdentifiers(false, null, null, null);
        }

        JsonNode pharmacy = payload.get("Pharmacy");
        if (pharmacy == null || pharmacy.isNull()) {
            return new ExtractedPharmacyIdentifiers(false, null, null, null);
        }
        if (!pharmacy.isObject()) {
            return new ExtractedPharmacyIdentifiers(true, null, null, null);
        }

        String npi = firstPresentText(pharmacy, "NPINo", "NPI");
        String nabp = firstPresentText(pharmacy, "NABP", "NCPDP");
        String pharmacyId = firstPresentText(pharmacy, "PharmacyId");
        return new ExtractedPharmacyIdentifiers(true, npi, nabp, pharmacyId);
    }

    /**
     * Validates length and rejects ASCII control characters, then builds a Present identifier
     * carrying both the exact text and (when all-digits) its leading-zero-stripped form.
     */
    private static ParsedIdentifier validateAndBuildPresent(String exactText) {
        if (exactText.length() > MAX_IDENTIFIER_LENGTH) {
            return new ParsedIdentifier.InvalidFormat("exceeds_max_length");
        }

        boolean allAsciiDigits = true;
        for (int index = 0; index < exactText.length(); index++) {
            char ch = exactText.charAt(index);
            if (ch < 0x20 || ch == 0x7F) {
                return new ParsedIdentifier.InvalidFormat("contains_control_character");
            }
            if (ch < '0' || ch > '9') {
                allAsciiDigits = false;
            }
        }

        String canonicalDigits = allAsciiDigits ? stripLeadingZeros(exactText) : null;
        return new ParsedIdentifier.Present(exactText, canonicalDigits);
    }

    /**
     * Removes leading zeros from an all-digit string while preserving a single "0" for all-zero values
     * (e.g., "00123" -> "123", "000" -> "0"). Used only for conflict detection, never as the primary key.
     */
    public static String stripLeadingZeros(String digits) {
        int index = 0;
        while (index < digits.length() - 1 && digits.charAt(index) == '0') {
            index++;
        }
        return digits.substring(index);
    }

    /** Returns the first non-blank scalar text value among the given candidate JSON field names. */
    private static String firstPresentText(JsonNode parent, String... fieldNames) {
        for (String fieldName : fieldNames) {
            String value = cleanOptionalText(parent.get(fieldName));
            if (value != null) {
                return value;
            }
        }
        return null;
    }

    /** Extracts a trimmed string from a scalar JSON node, returning null if missing or blank. */
    private static String cleanOptionalText(JsonNode node) {
        if (node == null || node.isNull() || !node.isValueNode()) {
            return null;
        }
        String trimmed = node.asText().strip();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
