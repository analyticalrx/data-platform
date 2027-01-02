package com.analyticalrx.dataplatform.webhook;

import com.analyticalrx.dataplatform.identity.IdentityProvenance;
import com.analyticalrx.dataplatform.identity.IdentityReviewReason;
import com.analyticalrx.dataplatform.identity.PatientIdentifierKeyRing;
import com.analyticalrx.dataplatform.identity.PatientIdentifierKeyRing.EncryptedIdentifier;
import com.analyticalrx.dataplatform.identity.PatientIdentifierKeyRing.KeyedLookupToken;
import com.analyticalrx.dataplatform.identity.PatientResolutionResult;
import com.analyticalrx.dataplatform.identity.PatientResolutionResult.ResolutionOutcome;
import com.analyticalrx.dataplatform.identity.SourceIdentifierParser.ParsedIdentifier;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * V2 schema (app.* + restricted.*) transactional patient identity resolver.
 * Assumes the caller has set transaction-local RLS context (app.tenant_id).
 */
@Service
public class V2PatientIdentityService {

    public static final String IDENTIFIER_TYPE_PATIENT_NO = "PATIENT_NO";

    private record StoredSourceReference(
            long id,
            long patientId,
            String exactLookupToken,
            String lookupKeyId,
            byte[] encryptedIdentifier,
            String status
    ) {
    }

    private final JdbcTemplate jdbc;
    private final PatientIdentifierKeyRing keyRing;

    public V2PatientIdentityService(
            @Qualifier("ingestionJdbcTemplate") JdbcTemplate jdbc,
            PatientIdentifierKeyRing keyRing
    ) {
        this.jdbc = jdbc;
        this.keyRing = keyRing;
    }

    /**
     * Resolves a parsed vendor PatientNo into a stable internal {@code app.patient.id}.
     * Missing, malformed, or unscoped identifiers are routed to {@code app.patient_identity_review}
     * instead of failing the ingestion pipeline or guessing a match.
     */
    @Transactional(propagation = Propagation.REQUIRED)
    public PatientResolutionResult resolvePatientNumber(
            long tenantId,
            String sourceSystem,
            String issuingScope,
            boolean storeEncryptedIdentifier,
            ParsedIdentifier parsedIdentifier,
            IdentityProvenance provenance
    ) {
        Objects.requireNonNull(provenance, "provenance is required");
        String normalizedSystem = normalizeSourceSystem(sourceSystem);

        if (issuingScope == null || issuingScope.isBlank()) {
            long reviewId = recordReview(
                    tenantId, normalizedSystem, null, IdentityReviewReason.UNVERIFIED_ISSUING_SCOPE,
                    null, null, null, provenance);
            return new PatientResolutionResult.NeedsReview(reviewId, IdentityReviewReason.UNVERIFIED_ISSUING_SCOPE);
        }

        String normalizedScope = issuingScope.strip();

        return switch (parsedIdentifier) {
            case ParsedIdentifier.Missing ignored -> {
                long reviewId = recordReview(
                        tenantId, normalizedSystem, normalizedScope, IdentityReviewReason.MISSING_IDENTIFIER,
                        null, null, null, provenance);
                yield new PatientResolutionResult.NeedsReview(reviewId, IdentityReviewReason.MISSING_IDENTIFIER);
            }
            case ParsedIdentifier.InvalidFormat ignored -> {
                long reviewId = recordReview(
                        tenantId, normalizedSystem, normalizedScope, IdentityReviewReason.INVALID_IDENTIFIER_FORMAT,
                        null, null, null, provenance);
                yield new PatientResolutionResult.NeedsReview(reviewId, IdentityReviewReason.INVALID_IDENTIFIER_FORMAT);
            }
            case ParsedIdentifier.Present present -> resolvePresentIdentifier(
                    tenantId, normalizedSystem, normalizedScope, storeEncryptedIdentifier, present, provenance);
        };
    }

    /**
     * Idempotently inserts or updates an OPEN review row in {@code app.patient_identity_review}
     * for operator triage. Stores only safe tokens and internal IDs — never raw vendor PatientNo.
     */
    @Transactional(propagation = Propagation.REQUIRED)
    public long recordReview(
            long tenantId,
            String sourceSystem,
            String issuingScope,
            IdentityReviewReason reason,
            String exactLookupToken,
            Long candidatePatientId,
            Long conflictingPatientId,
            IdentityProvenance provenance
    ) {
        String normalizedSystem = normalizeSourceSystem(sourceSystem);
        String normalizedScope = issuingScope == null || issuingScope.isBlank() ? null : issuingScope.strip();

        String insertSql = """
                insert into app.patient_identity_review (
                    tenant_id, pharmacy_id, source_system, issuing_scope,
                    source_kind, source_reference_key, reason_code, status,
                    exact_lookup_token, candidate_patient_id, conflicting_patient_id,
                    raw_payload_archive_id
                )
                values (?, ?, ?, ?, ?, ?, ?, 'OPEN', ?, ?, ?, ?)
                on conflict (tenant_id, source_kind, source_reference_key, reason_code)
                do update set
                    updated_at = now(),
                    exact_lookup_token = coalesce(excluded.exact_lookup_token, app.patient_identity_review.exact_lookup_token),
                    candidate_patient_id = coalesce(excluded.candidate_patient_id, app.patient_identity_review.candidate_patient_id),
                    conflicting_patient_id = coalesce(excluded.conflicting_patient_id, app.patient_identity_review.conflicting_patient_id)
                returning id
                """;

        Long id = jdbc.queryForObject(
                insertSql,
                Long.class,
                tenantId,
                provenance.pharmacyId(),
                normalizedSystem,
                normalizedScope,
                provenance.sourceKind().name(),
                provenance.sourceReferenceKey(),
                reason.name(),
                exactLookupToken,
                candidatePatientId,
                conflictingPatientId,
                provenance.rawPayloadArchiveId()
        );
        return Objects.requireNonNull(id, "Failed to persist app.patient_identity_review");
    }

    /**
     * Executes the core transactional identity resolution algorithm under a PostgreSQL transaction
     * advisory lock so concurrent webhooks and reports for the same patient cannot create duplicates:
     * 1. Look up exact HMAC tokens (active + rotated keys).
     * 2. If matched on an old key, transparently upgrade the stored token to the active key.
     * 3. If no exact match exists, check leading-zero-stripped numeric equivalence tokens; if another
     *    patient matches numerically (e.g., "00123" vs "123"), route to review instead of auto-merging.
     * 4. Otherwise create a new {@code app.patient} and {@code restricted.patient_source_reference}.
     */
    private PatientResolutionResult resolvePresentIdentifier(
            long tenantId,
            String sourceSystem,
            String issuingScope,
            boolean storeEncryptedIdentifier,
            ParsedIdentifier.Present present,
            IdentityProvenance provenance
    ) {
        List<KeyedLookupToken> exactTokens = keyRing.computeCandidateExactLookupTokens(
                tenantId, sourceSystem, issuingScope, IDENTIFIER_TYPE_PATIENT_NO, present.exactValue());
        KeyedLookupToken activeExactToken = exactTokens.stream()
                .filter(KeyedLookupToken::activeKey)
                .findFirst()
                .orElse(exactTokens.getFirst());

        List<String> numericTokens = present.isAllDigits()
                ? keyRing.computeCandidateNumericEquivalenceTokens(
                tenantId, sourceSystem, issuingScope, IDENTIFIER_TYPE_PATIENT_NO, present.canonicalDigits())
                : List.of();
        KeyedLookupToken activeNumericToken = present.isAllDigits()
                ? keyRing.computeActiveNumericEquivalenceToken(
                tenantId, sourceSystem, issuingScope, IDENTIFIER_TYPE_PATIENT_NO, present.canonicalDigits())
                : null;

        String lockAnchor = present.isAllDigits() ? present.canonicalDigits() : present.exactValue();
        int tenantLockKey = Long.hashCode(tenantId);
        int identityLockKey = Objects.hash(sourceSystem, issuingScope, IDENTIFIER_TYPE_PATIENT_NO, lockAnchor);
        jdbc.queryForObject("select pg_advisory_xact_lock(?, ?)", Object.class, tenantLockKey, identityLockKey);

        List<StoredSourceReference> exactMatches = findByExactTokens(
                tenantId, sourceSystem, issuingScope, exactTokens);

        if (exactMatches.size() > 1) {
            long reviewId = recordReview(
                    tenantId, sourceSystem, issuingScope, IdentityReviewReason.CONFLICTING_MAPPING,
                    activeExactToken.tokenHex(), exactMatches.getFirst().patientId(),
                    exactMatches.get(1).patientId(), provenance);
            return new PatientResolutionResult.NeedsReview(reviewId, IdentityReviewReason.CONFLICTING_MAPPING);
        }

        if (exactMatches.size() == 1) {
            StoredSourceReference match = exactMatches.getFirst();
            if (!"active".equalsIgnoreCase(match.status())) {
                long reviewId = recordReview(
                        tenantId, sourceSystem, issuingScope, IdentityReviewReason.CONFLICTING_MAPPING,
                        activeExactToken.tokenHex(), match.patientId(), null, provenance);
                return new PatientResolutionResult.NeedsReview(reviewId, IdentityReviewReason.CONFLICTING_MAPPING);
            }

            boolean keyRotated = !activeExactToken.keyId().equals(match.lookupKeyId())
                    || !activeExactToken.tokenHex().equals(match.exactLookupToken());
            EncryptedIdentifier encrypted = storeEncryptedIdentifier && match.encryptedIdentifier() == null
                    ? keyRing.encryptOriginalIdentifier(
                    tenantId, sourceSystem, issuingScope, IDENTIFIER_TYPE_PATIENT_NO, present.exactValue())
                    : null;

            updateMatchedReference(
                    tenantId, match.id(), activeExactToken, activeNumericToken, encrypted, keyRotated);

            ResolutionOutcome outcome = keyRotated
                    ? ResolutionOutcome.KEY_ROTATED_MATCH
                    : ResolutionOutcome.MATCHED;
            recordProvenance(tenantId, match.patientId(), match.id(), outcome, provenance);
            return new PatientResolutionResult.Resolved(match.patientId(), match.id(), outcome);
        }

        if (!numericTokens.isEmpty()) {
            List<StoredSourceReference> numericMatches = findByNumericTokens(
                    tenantId, sourceSystem, issuingScope, numericTokens);
            if (!numericMatches.isEmpty()) {
                long reviewId = recordReview(
                        tenantId, sourceSystem, issuingScope, IdentityReviewReason.LEADING_ZERO_AMBIGUITY,
                        activeExactToken.tokenHex(), numericMatches.getFirst().patientId(), null, provenance);
                return new PatientResolutionResult.NeedsReview(reviewId, IdentityReviewReason.LEADING_ZERO_AMBIGUITY);
            }
        }

        Long patientId = jdbc.queryForObject(
                "insert into app.patient (tenant_id, status) values (?, 'active') returning id",
                Long.class,
                tenantId
        );
        long resolvedPatientId = Objects.requireNonNull(patientId, "Failed to insert app.patient");

        EncryptedIdentifier encrypted = storeEncryptedIdentifier
                ? keyRing.encryptOriginalIdentifier(
                tenantId, sourceSystem, issuingScope, IDENTIFIER_TYPE_PATIENT_NO, present.exactValue())
                : null;
        Long referenceId = jdbc.queryForObject(
                """
                insert into restricted.patient_source_reference (
                    tenant_id, patient_id, source_system, issuing_scope, identifier_type,
                    exact_lookup_token, lookup_key_id, numeric_equivalence_token,
                    encrypted_source_identifier, encryption_key_id,
                    status, established_by_source_kind, established_by_reference_key,
                    established_by_raw_archive_id
                )
                values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'active', ?, ?, ?)
                returning id
                """,
                Long.class,
                tenantId,
                resolvedPatientId,
                sourceSystem,
                issuingScope,
                IDENTIFIER_TYPE_PATIENT_NO,
                activeExactToken.tokenHex(),
                activeExactToken.keyId(),
                activeNumericToken == null ? null : activeNumericToken.tokenHex(),
                encrypted == null ? null : encrypted.ciphertext(),
                encrypted == null ? null : encrypted.keyId(),
                provenance.sourceKind().name(),
                provenance.sourceReferenceKey(),
                provenance.rawPayloadArchiveId()
        );
        long resolvedReferenceId = Objects.requireNonNull(
                referenceId, "Failed to insert restricted.patient_source_reference");

        recordProvenance(tenantId, resolvedPatientId, resolvedReferenceId, ResolutionOutcome.CREATED, provenance);
        return new PatientResolutionResult.Resolved(
                resolvedPatientId, resolvedReferenceId, ResolutionOutcome.CREATED);
    }

    /** Queries restricted.patient_source_reference by all candidate exact HMAC tokens (active + rotated). */
    private List<StoredSourceReference> findByExactTokens(
            long tenantId,
            String sourceSystem,
            String issuingScope,
            List<KeyedLookupToken> tokens
    ) {
        String[] tokenArray = tokens.stream().map(KeyedLookupToken::tokenHex).toArray(String[]::new);
        return jdbc.query(
                """
                select id, patient_id, exact_lookup_token, lookup_key_id, encrypted_source_identifier, status
                from restricted.patient_source_reference
                where tenant_id = ?
                  and source_system = ?
                  and issuing_scope = ?
                  and identifier_type = ?
                  and exact_lookup_token = any(?)
                order by id
                """,
                (rs, rowNum) -> new StoredSourceReference(
                        rs.getLong("id"),
                        rs.getLong("patient_id"),
                        rs.getString("exact_lookup_token"),
                        rs.getString("lookup_key_id"),
                        rs.getBytes("encrypted_source_identifier"),
                        rs.getString("status")
                ),
                tenantId,
                sourceSystem,
                issuingScope,
                IDENTIFIER_TYPE_PATIENT_NO,
                tokenArray
        );
    }

    /** Queries restricted.patient_source_reference by leading-zero-stripped HMAC tokens to detect conflicts. */
    private List<StoredSourceReference> findByNumericTokens(
            long tenantId,
            String sourceSystem,
            String issuingScope,
            List<String> tokens
    ) {
        String[] tokenArray = tokens.toArray(String[]::new);
        return jdbc.query(
                """
                select id, patient_id, exact_lookup_token, lookup_key_id, encrypted_source_identifier, status
                from restricted.patient_source_reference
                where tenant_id = ?
                  and source_system = ?
                  and issuing_scope = ?
                  and identifier_type = ?
                  and numeric_equivalence_token = any(?)
                order by id
                """,
                (rs, rowNum) -> new StoredSourceReference(
                        rs.getLong("id"),
                        rs.getLong("patient_id"),
                        rs.getString("exact_lookup_token"),
                        rs.getString("lookup_key_id"),
                        rs.getBytes("encrypted_source_identifier"),
                        rs.getString("status")
                ),
                tenantId,
                sourceSystem,
                issuingScope,
                IDENTIFIER_TYPE_PATIENT_NO,
                tokenArray
        );
    }

    /**
     * Refreshes last_seen_at on a matched source reference, backfills optional encrypted ID if enabled,
     * and promotes the lookup token to the active key when the match came from a previous rotated key.
     */
    private void updateMatchedReference(
            long tenantId,
            long referenceId,
            KeyedLookupToken activeExactToken,
            KeyedLookupToken activeNumericToken,
            EncryptedIdentifier encrypted,
            boolean keyRotated
    ) {
        if (keyRotated) {
            jdbc.update(
                    """
                    update restricted.patient_source_reference
                    set exact_lookup_token = ?,
                        lookup_key_id = ?,
                        numeric_equivalence_token = coalesce(?, numeric_equivalence_token),
                        encrypted_source_identifier = coalesce(?, encrypted_source_identifier),
                        encryption_key_id = coalesce(?, encryption_key_id),
                        last_seen_at = now(),
                        updated_at = now()
                    where tenant_id = ? and id = ?
                    """,
                    activeExactToken.tokenHex(),
                    activeExactToken.keyId(),
                    activeNumericToken == null ? null : activeNumericToken.tokenHex(),
                    encrypted == null ? null : encrypted.ciphertext(),
                    encrypted == null ? null : encrypted.keyId(),
                    tenantId,
                    referenceId
            );
        } else {
            jdbc.update(
                    """
                    update restricted.patient_source_reference
                    set encrypted_source_identifier = coalesce(?, encrypted_source_identifier),
                        encryption_key_id = coalesce(?, encryption_key_id),
                        last_seen_at = now(),
                        updated_at = now()
                    where tenant_id = ? and id = ?
                    """,
                    encrypted == null ? null : encrypted.ciphertext(),
                    encrypted == null ? null : encrypted.keyId(),
                    tenantId,
                    referenceId
            );
        }
    }

    /** Records an idempotent audit row in restricted.patient_source_provenance linking this source event/upload. */
    private void recordProvenance(
            long tenantId,
            long patientId,
            long referenceId,
            ResolutionOutcome outcome,
            IdentityProvenance provenance
    ) {
        jdbc.update(
                """
                insert into restricted.patient_source_provenance (
                    tenant_id, patient_id, patient_source_reference_id, pharmacy_id,
                    source_kind, source_reference_key, resolution_outcome, raw_payload_archive_id
                )
                values (?, ?, ?, ?, ?, ?, ?, ?)
                on conflict (tenant_id, source_kind, source_reference_key)
                do nothing
                """,
                tenantId,
                patientId,
                referenceId,
                provenance.pharmacyId(),
                provenance.sourceKind().name(),
                provenance.sourceReferenceKey(),
                outcome.name(),
                provenance.rawPayloadArchiveId()
        );
    }

    /** Trims and lowercases the source system identifier (e.g., "PrimeRx" -> "primerx"). */
    private static String normalizeSourceSystem(String sourceSystem) {
        if (sourceSystem == null || sourceSystem.isBlank()) {
            throw new IllegalArgumentException("sourceSystem is required");
        }
        return sourceSystem.strip().toLowerCase(Locale.ROOT);
    }
}
