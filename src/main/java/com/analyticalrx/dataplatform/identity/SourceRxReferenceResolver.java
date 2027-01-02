package com.analyticalrx.dataplatform.identity;

import com.analyticalrx.dataplatform.auth.access.TenantSchemaResolver;
import com.analyticalrx.dataplatform.identity.SourceIdentifierParser.ParsedIdentifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;

/**
 * Resolves and links restricted prescription and refill-cycle references in source_rx_reference,
 * enforcing leading-zero distinctness and prescription-to-patient consistency.
 */
@Service
public class SourceRxReferenceResolver {

    public sealed interface RxFillResolutionResult
            permits RxFillResolutionResult.Linked, RxFillResolutionResult.NotApplicable, RxFillResolutionResult.NeedsReview {

        record Linked(
                long sourceRxReferenceId,
                String prescriptionReferenceToken,
                String fillReferenceToken
        ) implements RxFillResolutionResult {
        }

        record NotApplicable() implements RxFillResolutionResult {
        }

        record NeedsReview(
                long reviewId,
                IdentityReviewReason reason
        ) implements RxFillResolutionResult {
        }
    }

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
    private final TenantSchemaResolver tenantSchemas;
    private final PatientIdentityResolver patientResolver;
    private final SecureRandom secureRandom = new SecureRandom();

    public SourceRxReferenceResolver(
            JdbcTemplate jdbc,
            TenantSchemaResolver tenantSchemas,
            PatientIdentityResolver patientResolver
    ) {
        this.jdbc = jdbc;
        this.tenantSchemas = tenantSchemas;
        this.patientResolver = patientResolver;
    }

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
            long reviewId = patientResolver.recordReview(
                    tenantId, sourceSystem, issuingScope, IdentityReviewReason.MISSING_IDENTIFIER,
                    null, resolvedPatientId, null, provenance);
            return new RxFillResolutionResult.NeedsReview(reviewId, IdentityReviewReason.MISSING_IDENTIFIER);
        }
        if (rxNoParsed instanceof ParsedIdentifier.InvalidFormat || refillNoParsed instanceof ParsedIdentifier.InvalidFormat) {
            long reviewId = patientResolver.recordReview(
                    tenantId, sourceSystem, issuingScope, IdentityReviewReason.INVALID_IDENTIFIER_FORMAT,
                    null, resolvedPatientId, null, provenance);
            return new RxFillResolutionResult.NeedsReview(reviewId, IdentityReviewReason.INVALID_IDENTIFIER_FORMAT);
        }

        ParsedIdentifier.Present rxPresent = (ParsedIdentifier.Present) rxNoParsed;
        ParsedIdentifier.Present refillPresent = (ParsedIdentifier.Present) refillNoParsed;
        String schema = tenantSchemas.findActiveSchemaName(tenantId);

        String rxLockAnchor = rxPresent.isAllDigits() ? rxPresent.canonicalDigits() : rxPresent.exactValue();
        int lockKey1 = Long.hashCode(tenantId);
        int lockKey2 = Objects.hash("source_rx_reference", pharmacyId, sourceSystem, rxLockAnchor);
        jdbc.queryForObject("select pg_advisory_xact_lock(?, ?)", Object.class, lockKey1, lockKey2);

        List<StoredRxReference> candidates = loadCandidateRxReferences(schema, tenantId, pharmacyId, sourceSystem, rxPresent);

        for (StoredRxReference candidate : candidates) {
            if (!candidate.rxNo().equals(rxPresent.exactValue())) {
                long reviewId = patientResolver.recordReview(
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
            if (row.patientId() != null) {
                if (existingPrescriptionPatientId != null && !existingPrescriptionPatientId.equals(row.patientId())) {
                    long reviewId = patientResolver.recordReview(
                            tenantId, sourceSystem, issuingScope, IdentityReviewReason.PRESCRIPTION_PATIENT_CONFLICT,
                            null, resolvedPatientId, existingPrescriptionPatientId, provenance);
                    return new RxFillResolutionResult.NeedsReview(reviewId, IdentityReviewReason.PRESCRIPTION_PATIENT_CONFLICT);
                }
                existingPrescriptionPatientId = row.patientId();
            }
            if (Objects.equals(row.refillNo(), refillPresent.exactValue())) {
                exactFillMatch = row;
            }
        }

        if (existingPrescriptionPatientId != null && resolvedPatientId != null
                && !existingPrescriptionPatientId.equals(resolvedPatientId)) {
            long reviewId = patientResolver.recordReview(
                    tenantId, sourceSystem, issuingScope, IdentityReviewReason.PRESCRIPTION_PATIENT_CONFLICT,
                    null, resolvedPatientId, existingPrescriptionPatientId, provenance);
            return new RxFillResolutionResult.NeedsReview(reviewId, IdentityReviewReason.PRESCRIPTION_PATIENT_CONFLICT);
        }

        if (exactFillMatch == null && refillPresent.isAllDigits()) {
            for (StoredRxReference row : candidates) {
                if (row.refillNo() != null && isAllAsciiDigits(row.refillNo())
                        && SourceIdentifierParser.stripLeadingZeros(row.refillNo()).equals(refillPresent.canonicalDigits())) {
                    long reviewId = patientResolver.recordReview(
                            tenantId, sourceSystem, issuingScope, IdentityReviewReason.LEADING_ZERO_AMBIGUITY,
                            null, resolvedPatientId, existingPrescriptionPatientId, provenance);
                    return new RxFillResolutionResult.NeedsReview(reviewId, IdentityReviewReason.LEADING_ZERO_AMBIGUITY);
                }
            }
        }

        Long effectivePatientId = resolvedPatientId != null ? resolvedPatientId : existingPrescriptionPatientId;

        if (exactFillMatch != null) {
            String fillToken = exactFillMatch.fillReferenceToken() != null
                    ? exactFillMatch.fillReferenceToken()
                    : generateOpaqueToken("fill_");
            String updateSql = """
                    update %s.source_rx_reference
                    set fill_reference_token = ?,
                        patient_id = coalesce(patient_id, ?),
                        last_seen_at = now(),
                        updated_at = now()
                    where id = ? and tenant_id = ?
                    """.formatted(schema);
            jdbc.update(updateSql, fillToken, effectivePatientId, exactFillMatch.id(), tenantId);
            backfillSiblingCyclesPatientId(schema, tenantId, pharmacyId, sourceSystem, rxPresent.exactValue(), effectivePatientId);
            return new RxFillResolutionResult.Linked(
                    exactFillMatch.id(), exactFillMatch.prescriptionReferenceToken(), fillToken);
        }

        String prescriptionToken = existingPrescriptionToken != null
                ? existingPrescriptionToken
                : generateOpaqueToken("rx_");
        String fillToken = generateOpaqueToken("fill_");

        String insertSql = """
                insert into %s.source_rx_reference (
                    tenant_id, pharmacy_id, patient_id, source_system, source_pharmacy_id,
                    rx_no, refill_no, prescription_reference_token, fill_reference_token
                )
                values (?, ?, ?, ?, ?, ?, ?, ?, ?)
                returning id
                """.formatted(schema);

        Long insertedId = jdbc.queryForObject(
                insertSql,
                Long.class,
                tenantId,
                pharmacyId,
                effectivePatientId,
                sourceSystem,
                sourcePharmacyId,
                rxPresent.exactValue(),
                refillPresent.exactValue(),
                prescriptionToken,
                fillToken
        );
        backfillSiblingCyclesPatientId(schema, tenantId, pharmacyId, sourceSystem, rxPresent.exactValue(), effectivePatientId);

        return new RxFillResolutionResult.Linked(
                Objects.requireNonNull(insertedId, "Failed to insert source_rx_reference"),
                prescriptionToken,
                fillToken
        );
    }

    public static ParsedIdentifier computeReportTargetRefillNumber(
            RefillCycleMapping mapping,
            ParsedIdentifier reportNRefill
    ) {
        if (mapping == RefillCycleMapping.UNCONFIRMED) {
            throw new IllegalStateException("Automatic cycle mapping must not run when refill_cycle_mapping is UNCONFIRMED");
        }
        if (!(reportNRefill instanceof ParsedIdentifier.Present present)) {
            return reportNRefill;
        }
        if (mapping == RefillCycleMapping.NREFILL_EQUALS_REFILL_NO) {
            return present;
        }
        if (!present.isAllDigits()) {
            return new ParsedIdentifier.InvalidFormat("non_numeric_nrefill");
        }
        if (present.exactValue().length() > 1 && present.exactValue().startsWith("0")) {
            // Preserve leading-zero distinctness rather than stripping leading zeros silently during +1 arithmetic.
            return new ParsedIdentifier.InvalidFormat("leading_zero_nrefill_requires_confirmation");
        }
        try {
            long nextCycle = Math.addExact(Long.parseLong(present.exactValue()), 1L);
            String nextText = Long.toString(nextCycle);
            return new ParsedIdentifier.Present(nextText, nextText);
        } catch (NumberFormatException | ArithmeticException overflow) {
            return new ParsedIdentifier.InvalidFormat("nrefill_overflow");
        }
    }

    private List<StoredRxReference> loadCandidateRxReferences(
            String schema,
            long tenantId,
            long pharmacyId,
            String sourceSystem,
            ParsedIdentifier.Present rxPresent
    ) {
        if (rxPresent.isAllDigits()) {
            String sql = """
                    select id, patient_id, rx_no, refill_no, prescription_reference_token, fill_reference_token
                    from %s.source_rx_reference
                    where tenant_id = ?
                      and pharmacy_id = ?
                      and lower(source_system) = lower(?)
                      and (
                          rx_no = ?
                          or (rx_no ~ '^[0-9]+$' and coalesce(nullif(ltrim(rx_no, '0'), ''), '0') = ?)
                      )
                    order by id
                    for update
                    """.formatted(schema);
            return jdbc.query(
                    sql,
                    (rs, rowNum) -> new StoredRxReference(
                            rs.getLong("id"),
                            rs.getObject("patient_id", Long.class),
                            rs.getString("rx_no"),
                            rs.getString("refill_no"),
                            rs.getString("prescription_reference_token"),
                            rs.getString("fill_reference_token")
                    ),
                    tenantId,
                    pharmacyId,
                    sourceSystem,
                    rxPresent.exactValue(),
                    rxPresent.canonicalDigits()
            );
        }

        String sql = """
                select id, patient_id, rx_no, refill_no, prescription_reference_token, fill_reference_token
                from %s.source_rx_reference
                where tenant_id = ?
                  and pharmacy_id = ?
                  and lower(source_system) = lower(?)
                  and rx_no = ?
                order by id
                for update
                """.formatted(schema);
        return jdbc.query(
                sql,
                (rs, rowNum) -> new StoredRxReference(
                        rs.getLong("id"),
                        rs.getObject("patient_id", Long.class),
                        rs.getString("rx_no"),
                        rs.getString("refill_no"),
                        rs.getString("prescription_reference_token"),
                        rs.getString("fill_reference_token")
                ),
                tenantId,
                pharmacyId,
                sourceSystem,
                rxPresent.exactValue()
        );
    }

    private void backfillSiblingCyclesPatientId(
            String schema,
            long tenantId,
            long pharmacyId,
            String sourceSystem,
            String exactRxNo,
            Long effectivePatientId
    ) {
        if (effectivePatientId == null) {
            return;
        }
        String sql = """
                update %s.source_rx_reference
                set patient_id = ?, updated_at = now()
                where tenant_id = ?
                  and pharmacy_id = ?
                  and lower(source_system) = lower(?)
                  and rx_no = ?
                  and patient_id is null
                """.formatted(schema);
        jdbc.update(sql, effectivePatientId, tenantId, pharmacyId, sourceSystem, exactRxNo);
    }

    private String generateOpaqueToken(String prefix) {
        byte[] randomBytes = new byte[16];
        secureRandom.nextBytes(randomBytes);
        return prefix + HexFormat.of().formatHex(randomBytes);
    }

    private static boolean isAllAsciiDigits(String text) {
        if (text.isEmpty()) {
            return false;
        }
        for (int index = 0; index < text.length(); index++) {
            char ch = text.charAt(index);
            if (ch < '0' || ch > '9') {
                return false;
            }
        }
        return true;
    }
}
