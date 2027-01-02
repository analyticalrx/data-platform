package com.analyticalrx.dataplatform.webhook;

import com.analyticalrx.dataplatform.identity.IdentityProvenance;
import com.analyticalrx.dataplatform.identity.IdentityReviewReason;
import com.analyticalrx.dataplatform.identity.SourceIdentifierParser.ParsedIdentifier;
import com.analyticalrx.dataplatform.identity.SourceRxReferenceResolver.RxFillResolutionResult;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;

/**
 * V2 schema (restricted.source_rx_reference) prescription and fill token resolver.
 * Assumes the caller has set transaction-local RLS context (app.tenant_id).
 */
@Service
public class V2SourceRxReferenceService {

    private record StoredRxReference(
            long id,
            Long patientId,
            String rxNo,
            String refillNo,
            String prescriptionReferenceToken,
            String fillReferenceToken
    ) {
    }

    private final JdbcTemplate jdbc;
    private final V2PatientIdentityService patientService;
    private final SecureRandom secureRandom = new SecureRandom();

    public V2SourceRxReferenceService(
            @Qualifier("ingestionJdbcTemplate") JdbcTemplate jdbc,
            V2PatientIdentityService patientService
    ) {
        this.jdbc = jdbc;
        this.patientService = patientService;
    }

    /**
     * Resolves a vendor (RxNo, RefillNo) pair into opaque internal {@code prescription_reference_token}
     * and {@code fill_reference_token} values inside {@code restricted.source_rx_reference}.
     * Uses a per-Rx PostgreSQL advisory lock so concurrent events for the same prescription share one
     * prescription token while each distinct refill cycle gets its own fill token. Leading-zero
     * conflicts or patient mismatches on the same Rx are routed to {@code app.patient_identity_review}.
     */
    @Transactional(propagation = Propagation.REQUIRED)
    public RxFillResolutionResult resolveFillReference(
            long tenantId,
            long pharmacyId,
            String sourcePharmacyId,
            String sourceSystem,
            String issuingScope,
            ParsedIdentifier rxNoParsed,
            ParsedIdentifier refillNoParsed,
            Long resolvedPatientId,
            IdentityProvenance provenance
    ) {
        if (rxNoParsed instanceof ParsedIdentifier.Missing && refillNoParsed instanceof ParsedIdentifier.Missing) {
            return new RxFillResolutionResult.NotApplicable();
        }
        if (rxNoParsed instanceof ParsedIdentifier.Missing || refillNoParsed instanceof ParsedIdentifier.Missing) {
            long reviewId = patientService.recordReview(
                    tenantId, sourceSystem, issuingScope, IdentityReviewReason.MISSING_IDENTIFIER,
                    null, resolvedPatientId, null, provenance);
            return new RxFillResolutionResult.NeedsReview(reviewId, IdentityReviewReason.MISSING_IDENTIFIER);
        }
        if (rxNoParsed instanceof ParsedIdentifier.InvalidFormat || refillNoParsed instanceof ParsedIdentifier.InvalidFormat) {
            long reviewId = patientService.recordReview(
                    tenantId, sourceSystem, issuingScope, IdentityReviewReason.INVALID_IDENTIFIER_FORMAT,
                    null, resolvedPatientId, null, provenance);
            return new RxFillResolutionResult.NeedsReview(reviewId, IdentityReviewReason.INVALID_IDENTIFIER_FORMAT);
        }

        ParsedIdentifier.Present rxPresent = (ParsedIdentifier.Present) rxNoParsed;
        ParsedIdentifier.Present refillPresent = (ParsedIdentifier.Present) refillNoParsed;

        String rxLockAnchor = rxPresent.isAllDigits() ? rxPresent.canonicalDigits() : rxPresent.exactValue();
        int lockKey1 = Long.hashCode(tenantId);
        int lockKey2 = Objects.hash("v2_source_rx_reference", pharmacyId, sourceSystem, rxLockAnchor);
        jdbc.queryForObject("select pg_advisory_xact_lock(?, ?)", Object.class, lockKey1, lockKey2);

        List<StoredRxReference> candidates = loadCandidateRxReferences(tenantId, pharmacyId, sourceSystem, rxPresent);

        for (StoredRxReference candidate : candidates) {
            if (!candidate.rxNo().equals(rxPresent.exactValue())) {
                long reviewId = patientService.recordReview(
                        tenantId, sourceSystem, issuingScope, IdentityReviewReason.LEADING_ZERO_AMBIGUITY,
                        null, resolvedPatientId, candidate.patientId(), provenance);
                return new RxFillResolutionResult.NeedsReview(reviewId, IdentityReviewReason.LEADING_ZERO_AMBIGUITY);
            }
        }

        Long existingPrescriptionPatientId = null;
        String existingPrescriptionToken = null;
        StoredRxReference exactFillMatch = null;

        for (StoredRxReference row : candidates) {
            if (existingPrescriptionToken == null && row.prescriptionReferenceToken() != null) {
                existingPrescriptionToken = row.prescriptionReferenceToken();
            }
            if (existingPrescriptionPatientId == null && row.patientId() != null) {
                existingPrescriptionPatientId = row.patientId();
            }
            if (Objects.equals(row.refillNo(), refillPresent.exactValue())) {
                exactFillMatch = row;
            } else if (refillPresent.isAllDigits()
                    && row.refillNo() != null
                    && isAllDigits(row.refillNo())
                    && stripLeadingZeros(row.refillNo()).equals(refillPresent.canonicalDigits())) {
                long reviewId = patientService.recordReview(
                        tenantId, sourceSystem, issuingScope, IdentityReviewReason.LEADING_ZERO_AMBIGUITY,
                        null, resolvedPatientId, row.patientId(), provenance);
                return new RxFillResolutionResult.NeedsReview(reviewId, IdentityReviewReason.LEADING_ZERO_AMBIGUITY);
            }
        }

        if (existingPrescriptionPatientId != null
                && resolvedPatientId != null
                && !existingPrescriptionPatientId.equals(resolvedPatientId)) {
            long reviewId = patientService.recordReview(
                    tenantId, sourceSystem, issuingScope, IdentityReviewReason.PRESCRIPTION_PATIENT_CONFLICT,
                    null, resolvedPatientId, existingPrescriptionPatientId, provenance);
            return new RxFillResolutionResult.NeedsReview(reviewId, IdentityReviewReason.PRESCRIPTION_PATIENT_CONFLICT);
        }

        if (exactFillMatch != null) {
            jdbc.update(
                    """
                    update restricted.source_rx_reference
                    set patient_id = coalesce(patient_id, ?),
                        last_seen_at = now(),
                        updated_at = now()
                    where tenant_id = ? and id = ?
                    """,
                    resolvedPatientId,
                    tenantId,
                    exactFillMatch.id()
            );
            return new RxFillResolutionResult.Linked(
                    exactFillMatch.id(),
                    exactFillMatch.prescriptionReferenceToken(),
                    exactFillMatch.fillReferenceToken()
            );
        }

        String prescriptionToken = existingPrescriptionToken != null
                ? existingPrescriptionToken
                : generateToken("rx_");
        String fillToken = generateToken("fill_");

        Long insertedId = jdbc.queryForObject(
                """
                insert into restricted.source_rx_reference (
                    tenant_id, pharmacy_id, patient_id, source_system, source_pharmacy_id,
                    rx_no, refill_no, prescription_reference_token, fill_reference_token
                )
                values (?, ?, ?, ?, ?, ?, ?, ?, ?)
                returning id
                """,
                Long.class,
                tenantId,
                pharmacyId,
                resolvedPatientId,
                sourceSystem,
                sourcePharmacyId,
                rxPresent.exactValue(),
                refillPresent.exactValue(),
                prescriptionToken,
                fillToken
        );

        return new RxFillResolutionResult.Linked(
                Objects.requireNonNull(insertedId, "Failed to insert restricted.source_rx_reference"),
                prescriptionToken,
                fillToken
        );
    }

    /**
     * Loads all existing source_rx_reference rows for the same pharmacy that match rxNo either
     * verbatim or after stripping leading zeros (so leading-zero conflicts can be flagged for review).
     */
    private List<StoredRxReference> loadCandidateRxReferences(
            long tenantId,
            long pharmacyId,
            String sourceSystem,
            ParsedIdentifier.Present rxPresent
    ) {
        if (rxPresent.isAllDigits()) {
            return jdbc.query(
                    """
                    select id, patient_id, rx_no, refill_no,
                           prescription_reference_token, fill_reference_token
                    from restricted.source_rx_reference
                    where tenant_id = ?
                      and pharmacy_id = ?
                      and source_system = ?
                      and (
                          rx_no = ?
                          or (rx_no ~ '^[0-9]+$' and coalesce(nullif(ltrim(rx_no, '0'), ''), '0') = ?)
                      )
                    order by id
                    """,
                    (rs, rowNum) -> mapStoredRxReference(rs),
                    tenantId,
                    pharmacyId,
                    sourceSystem,
                    rxPresent.exactValue(),
                    rxPresent.canonicalDigits()
            );
        }

        return jdbc.query(
                """
                select id, patient_id, rx_no, refill_no,
                       prescription_reference_token, fill_reference_token
                from restricted.source_rx_reference
                where tenant_id = ?
                  and pharmacy_id = ?
                  and source_system = ?
                  and rx_no = ?
                order by id
                """,
                (rs, rowNum) -> mapStoredRxReference(rs),
                tenantId,
                pharmacyId,
                sourceSystem,
                rxPresent.exactValue()
        );
    }

    /** Maps a single JDBC row from restricted.source_rx_reference into a StoredRxReference record. */
    private static StoredRxReference mapStoredRxReference(java.sql.ResultSet rs) throws java.sql.SQLException {
        long patientIdRaw = rs.getLong("patient_id");
        Long patientId = rs.wasNull() ? null : patientIdRaw;
        return new StoredRxReference(
                rs.getLong("id"),
                patientId,
                rs.getString("rx_no"),
                rs.getString("refill_no"),
                rs.getString("prescription_reference_token"),
                rs.getString("fill_reference_token")
        );
    }

    /** Generates a 128-bit cryptographically random opaque token (e.g., "rx_..." or "fill_..."). */
    private String generateToken(String prefix) {
        byte[] bytes = new byte[16];
        secureRandom.nextBytes(bytes);
        return prefix + HexFormat.of().formatHex(bytes);
    }

    /** Returns true if every character in the non-empty string is an ASCII digit ('0'..'9'). */
    private static boolean isAllDigits(String value) {
        if (value.isEmpty()) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }

    /** Strips leading zeros from an all-digit string while keeping at least one digit ("000" -> "0"). */
    private static String stripLeadingZeros(String digits) {
        int index = 0;
        while (index < digits.length() - 1 && digits.charAt(index) == '0') {
            index++;
        }
        return digits.substring(index);
    }
}
