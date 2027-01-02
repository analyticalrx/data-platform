package com.analyticalrx.dataplatform.identity;

import com.analyticalrx.dataplatform.identity.SourceIdentifierParser.ExtractedPharmacyIdentifiers;
import com.analyticalrx.dataplatform.identity.SourceIdentifierParser.ParsedIdentifier;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SourceIdentifierParserTest {

    private final ObjectMapper mapper = new ObjectMapper();

    /**
     * Verifies prescription webhook parsing: accepts numeric RxNo/RefillNo and string Patient.PatientNo,
     * preserves exact leading zeros ("00123") alongside canonical digits ("123"), and extracts NPI/NABP.
     */
    @Test
    void acceptsDocumentedIntegerAndStringFormsAndPreservesLeadingZeros() throws Exception {
        var guideRxWebhook = mapper.readTree("""
                {
                  "Event": "RxBilled",
                  "RxNo": 2926174,
                  "RefillNo": 0,
                  "Patient": { "PatientNo": "00123" },
                  "Pharmacy": { "NPINo": "5164087209", "NABP": "5163187" }
                }
                """);

        ParsedIdentifier.Present patientNo = assertInstanceOf(
                ParsedIdentifier.Present.class,
                SourceIdentifierParser.extractWebhookPatientNumber(guideRxWebhook, "RxBilled")
        );
        assertEquals("00123", patientNo.exactValue());
        assertEquals("123", patientNo.canonicalDigits());

        ParsedIdentifier.Present rxNo = assertInstanceOf(
                ParsedIdentifier.Present.class,
                SourceIdentifierParser.fromJsonNode(guideRxWebhook.get("RxNo"))
        );
        assertEquals("2926174", rxNo.exactValue());

        ParsedIdentifier.Present refillNo = assertInstanceOf(
                ParsedIdentifier.Present.class,
                SourceIdentifierParser.fromJsonNode(guideRxWebhook.get("RefillNo"))
        );
        assertEquals("0", refillNo.exactValue());

        ExtractedPharmacyIdentifiers pharmacy = SourceIdentifierParser.extractWebhookPharmacy(guideRxWebhook);
        assertTrue(pharmacy.pharmacyObjectPresent());
        assertEquals("5164087209", pharmacy.npi());
        assertEquals("5163187", pharmacy.nabp());
        assertNull(pharmacy.sourcePharmacyId());
    }

    /**
     * Verifies PatientCreated/PatientInfoUpdated parsing where PrimeRx sends numeric PatientNo
     * at the JSON root and omits the Pharmacy object completely.
     */
    @Test
    void extractsRootNumericPatientNoFromPatientEventsWithoutPharmacy() throws Exception {
        var patientCreated = mapper.readTree("""
                {
                  "Event": "PatientCreated",
                  "PatientNo": 130,
                  "LastName": "NEW",
                  "FirstName": "PATIENT"
                }
                """);

        ParsedIdentifier.Present patientNo = assertInstanceOf(
                ParsedIdentifier.Present.class,
                SourceIdentifierParser.extractWebhookPatientNumber(patientCreated, "PatientCreated")
        );
        assertEquals("130", patientNo.exactValue());
        assertNotEquals("00130", patientNo.exactValue());

        ExtractedPharmacyIdentifiers pharmacy = SourceIdentifierParser.extractWebhookPharmacy(patientCreated);
        assertFalse(pharmacy.pharmacyObjectPresent());
        assertFalse(pharmacy.hasAnyIdentifier());
    }

    /**
     * Verifies that ERxReceived payloads (which omit root "Event" in the PrimeRx guide)
     * are detected via the presence of "ERxDetails" even when meta.eventType is "UNKNOWN".
     */
    @Test
    void detectsGuideErxReceivedWhenRootEventFieldIsOmitted() throws Exception {
        var erxPayload = mapper.readTree("""
                {
                  "ERxDetails": { "PrescriptionDetails": { "MSGTYPE": "NewRx" } },
                  "Patient": { "PatientNo": "130" },
                  "Pharmacy": { "NPINo": "5164087209", "NABP": "5163187" }
                }
                """);
        var metaWithUnknown = mapper.readTree("""
                { "eventType": "UNKNOWN", "source": "PrimeRx" }
                """);

        assertEquals("ERxReceived", SourceIdentifierParser.extractWebhookEventType(metaWithUnknown, erxPayload));
    }

    /**
     * Verifies that blank cells return Missing while malformed values (decimals, booleans,
     * negative numbers, and ASCII control characters) return InvalidFormat for review routing.
     */
    @Test
    void rejectsDecimalsBooleansNegativesAndBlankIdentifiers() throws Exception {
        assertInstanceOf(ParsedIdentifier.Missing.class, SourceIdentifierParser.fromReportCell("   "));
        assertInstanceOf(ParsedIdentifier.Missing.class, SourceIdentifierParser.fromJsonNode(null));
        assertInstanceOf(ParsedIdentifier.InvalidFormat.class,
                SourceIdentifierParser.fromJsonNode(mapper.readTree("130.5")));
        assertInstanceOf(ParsedIdentifier.InvalidFormat.class,
                SourceIdentifierParser.fromJsonNode(mapper.readTree("true")));
        assertInstanceOf(ParsedIdentifier.InvalidFormat.class,
                SourceIdentifierParser.fromJsonNode(mapper.readTree("-7")));
        assertInstanceOf(ParsedIdentifier.InvalidFormat.class,
                SourceIdentifierParser.fromReportCell("123\u0000"));
    }
}
