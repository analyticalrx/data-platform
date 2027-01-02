package com.analyticalrx.dataplatform.identity;

import com.analyticalrx.dataplatform.auth.access.TenantSchemaResolver;
import com.analyticalrx.dataplatform.auth.model.PlatformUserDetails;
import com.analyticalrx.dataplatform.identity.PatientIdentifierKeyRing.EncryptedIdentifier;
import com.analyticalrx.dataplatform.identity.PatientIdentifierKeyRing.KeyedLookupToken;
import com.analyticalrx.dataplatform.identity.PatientResolutionResult.ResolutionOutcome;
import com.analyticalrx.dataplatform.identity.SourceIdentifierParser.ParsedIdentifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Locale;
import java.util.NoSuchElementException;
import java.util.Objects;

/**
 * Shared transactional, idempotent patient identity resolver for restricted webhook and
 * report ingestion paths.
 */
@Service
public class PatientIdentityResolver {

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
    private final NamedParameterJdbcTemplate namedJdbc;
    private final TenantSchemaResolver tenantSchemas;
    private final PatientIdentifierKeyRing keyRing;

    public PatientIdentityResolver(
            NamedParameterJdbcTemplate namedJdbc,
            TenantSchemaResolver tenantSchemas,
            PatientIdentifierKeyRing keyRing
    ) {
        this.namedJdbc = namedJdbc;
        this.jdbc = namedJdbc.getJdbcTemplate();
        this.tenantSchemas = tenantSchemas;
        this.keyRing = keyRing;
    }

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
        String schema = tenantSchemas.findActiveSchemaName(tenantId);
        String normalizedSystem = normalizeSourceSystem(sourceSystem);

        if (issuingScope == null || issuingScope.isBlank()) {
            long reviewId = recordReviewInSchema(
                    schema, tenantId, normalizedSystem, null, IdentityReviewReason.UNVERIFIED_ISSUING_SCOPE,
                    null, null, null, provenance);
            return new PatientResolutionResult.NeedsReview(reviewId, IdentityReviewReason.UNVERIFIED_ISSUING_SCOPE);
        }

        String normalizedScope = issuingScope.strip();

        return switch (parsedIdentifier) {
            case ParsedIdentifier.Missing ignored -> {
                long reviewId = recordReviewInSchema(
                        schema, tenantId, normalizedSystem, normalizedScope, IdentityReviewReason.MISSING_IDENTIFIER,
                        null, null, null, provenance);
                yield new PatientResolutionResult.NeedsReview(reviewId, IdentityReviewReason.MISSING_IDENTIFIER);
            }
            case ParsedIdentifier.InvalidFormat ignored -> {
                long reviewId = recordReviewInSchema(
                        schema, tenantId, normalizedSystem, normalizedScope, IdentityReviewReason.INVALID_IDENTIFIER_FORMAT,
                        null, null, null, provenance);
                yield new PatientResolutionResult.NeedsReview(reviewId, IdentityReviewReason.INVALID_IDENTIFIER_FORMAT);
            }
            case ParsedIdentifier.Present present -> resolvePresentIdentifier(
                    schema, tenantId, normalizedSystem, normalizedScope, storeEncryptedIdentifier, present, provenance);
        };
    }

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
        String schema = tenantSchemas.findActiveSchemaName(tenantId);
        return recordReviewInSchema(
                schema,
                tenantId,
                normalizeSourceSystem(sourceSystem),
                issuingScope == null || issuingScope.isBlank() ? null : issuingScope.strip(),
                reason,
                exactLookupToken,
                candidatePatientId,
                conflictingPatientId,
                provenance
        );
    }

    @Transactional(propagation = Propagation.REQUIRED)
    public String retrieveOriginalIdentifierForApprovedWorkflow(
            PlatformUserDetails actor,
            long patientSourceReferenceId,
            String approvedPurpose
    ) {
        if (actor == null || !actor.isEnabled()) {
            throw new AccessDeniedException("Authentication is required for source identifier retrieval");
        }
        if (!actor.permissions().contains("patient_identity.review.read")) {
            throw new AccessDeniedException("Caller lacks permission to access restricted patient source references");
        }
        if (approvedPurpose == null || approvedPurpose.isBlank()) {
            throw new IllegalArgumentException("An explicit approved purpose is required for identifier retrieval");
        }

        String schema = tenantSchemas.findActiveSchemaName(actor);
        String selectSql = """
                select source_system, issuing_scope, identifier_type, encrypted_source_identifier, encryption_key_id
                from %s.patient_source_reference
                where id = ? and tenant_id = ?
                """.formatted(schema);

        record EncryptedRow(String sourceSystem, String issuingScope, String identifierType, byte[] ciphertext, String keyId) {
        }

        List<EncryptedRow> rows = jdbc.query(
                selectSql,
                (rs, rowNum) -> new EncryptedRow(
                        rs.getString("source_system"),
                        rs.getString("issuing_scope"),
                        rs.getString("identifier_type"),
                        rs.getBytes("encrypted_source_identifier"),
                        rs.getString("encryption_key_id")
                ),
                patientSourceReferenceId,
                actor.tenantId()
        );

        if (rows.isEmpty()) {
            throw new NoSuchElementException("Patient source reference not found in tenant scope");
        }

        EncryptedRow encryptedRow = rows.getFirst();
        if (encryptedRow.ciphertext() == null || encryptedRow.keyId() == null) {
            throw new IllegalStateException("Original source identifier was not retained in encrypted storage");
        }

        String decrypted = keyRing.decryptOriginalIdentifier(
                encryptedRow.keyId(),
                encryptedRow.ciphertext(),
                actor.tenantId(),
                encryptedRow.sourceSystem(),
                encryptedRow.issuingScope(),
                encryptedRow.identifierType()
        );

        String auditSql = """
                insert into control_plane.app_access_audit_event
                    (user_id, tenant_id, event_type, resource_type, resource_id, status, details)
                values (?, ?, 'admin_action', 'patient_source_reference', ?, 'success',
                        jsonb_build_object('action', 'decrypt_source_identifier', 'purpose', ?))
                """;
        jdbc.update(auditSql, actor.id(), actor.tenantId(), Long.toString(patientSourceReferenceId), approvedPurpose.strip());
        return decrypted;
    }

    private PatientResolutionResult resolvePresentIdentifier(
            String schema,
            long tenantId,
            String normalizedSystem,
            String normalizedScope,
            boolean storeEncryptedIdentifier,
            ParsedIdentifier.Present present,
            IdentityProvenance provenance
    ) {
        acquireIdentityAdvisoryLock(tenantId, normalizedSystem, normalizedScope, present);

        KeyedLookupToken activeExact = keyRing.computeActiveExactLookupToken(
                tenantId, normalizedSystem, normalizedScope, IDENTIFIER_TYPE_PATIENT_NO, present.exactValue());
        List<String> candidateExactTokens = keyRing.computeCandidateExactLookupTokens(
                        tenantId, normalizedSystem, normalizedScope, IDENTIFIER_TYPE_PATIENT_NO, present.exactValue())
                .stream()
                .map(KeyedLookupToken::tokenHex)
                .toList();

        String activeNumericToken = present.isAllDigits()
                ? keyRing.computeActiveNumericEquivalenceToken(
                        tenantId, normalizedSystem, normalizedScope, IDENTIFIER_TYPE_PATIENT_NO, present.canonicalDigits())
                .tokenHex()
                : null;

        List<StoredSourceReference> exactMatches = findExactMatchesForUpdate(
                schema, tenantId, normalizedSystem, normalizedScope, candidateExactTokens);

        if (!exactMatches.isEmpty()) {
            StoredSourceReference existing = exactMatches.getFirst();
            if ("conflict".equals(existing.status())) {
                long reviewId = recordReviewInSchema(
                        schema, tenantId, normalizedSystem, normalizedScope, IdentityReviewReason.CONFLICTING_MAPPING,
                        activeExact.tokenHex(), existing.patientId(), null, provenance);
                return new PatientResolutionResult.NeedsReview(reviewId, IdentityReviewReason.CONFLICTING_MAPPING);
            }

            boolean keyRotated = !existing.exactLookupToken().equals(activeExact.tokenHex())
                    || !existing.lookupKeyId().equals(activeExact.keyId());
            ResolutionOutcome outcome = keyRotated ? ResolutionOutcome.KEY_ROTATED_MATCH : ResolutionOutcome.MATCHED;

            EncryptedIdentifier newlyEncrypted = null;
            if (storeEncryptedIdentifier && existing.encryptedIdentifier() == null) {
                newlyEncrypted = keyRing.encryptOriginalIdentifier(
                        tenantId, normalizedSystem, normalizedScope, IDENTIFIER_TYPE_PATIENT_NO, present.exactValue());
            }

            updateExistingSourceReference(
                    schema, existing.id(), tenantId, activeExact, activeNumericToken, keyRotated, newlyEncrypted);
            recordProvenance(schema, tenantId, existing.patientId(), existing.id(), outcome, provenance);
            return new PatientResolutionResult.Resolved(existing.patientId(), existing.id(), outcome);
        }

        if (present.isAllDigits()) {
            List<String> candidateNumericTokens = keyRing.computeCandidateNumericEquivalenceTokens(
                    tenantId, normalizedSystem, normalizedScope, IDENTIFIER_TYPE_PATIENT_NO, present.canonicalDigits());
            List<StoredSourceReference> leadingZeroVariants = findNumericEquivalenceMatches(
                    schema, tenantId, normalizedSystem, normalizedScope, candidateNumericTokens);
            if (!leadingZeroVariants.isEmpty()) {
                long existingPatientId = leadingZeroVariants.getFirst().patientId();
                long reviewId = recordReviewInSchema(
                        schema, tenantId, normalizedSystem, normalizedScope, IdentityReviewReason.LEADING_ZERO_AMBIGUITY,
                        activeExact.tokenHex(), existingPatientId, null, provenance);
                return new PatientResolutionResult.NeedsReview(reviewId, IdentityReviewReason.LEADING_ZERO_AMBIGUITY);
            }
        }

        long patientId = insertPatient(schema, tenantId);
        EncryptedIdentifier encrypted = storeEncryptedIdentifier
                ? keyRing.encryptOriginalIdentifier(
                        tenantId, normalizedSystem, normalizedScope, IDENTIFIER_TYPE_PATIENT_NO, present.exactValue())
                : null;
        long sourceReferenceId = insertSourceReference(
                schema, tenantId, patientId, normalizedSystem, normalizedScope,
                activeExact, activeNumericToken, encrypted, provenance);
        recordProvenance(schema, tenantId, patientId, sourceReferenceId, ResolutionOutcome.CREATED, provenance);

        return new PatientResolutionResult.Resolved(patientId, sourceReferenceId, ResolutionOutcome.CREATED);
    }

    private void acquireIdentityAdvisoryLock(
            long tenantId,
            String normalizedSystem,
            String normalizedScope,
            ParsedIdentifier.Present present
    ) {
        int tenantLockKey = Long.hashCode(tenantId);
        String anchor = present.isAllDigits() ? present.canonicalDigits() : present.exactValue();
        int entityLockKey = Objects.hash(normalizedSystem, normalizedScope, IDENTIFIER_TYPE_PATIENT_NO, anchor);
        jdbc.queryForObject("select pg_advisory_xact_lock(?, ?)", Object.class, tenantLockKey, entityLockKey);
    }

    private List<StoredSourceReference> findExactMatchesForUpdate(
            String schema,
            long tenantId,
            String sourceSystem,
            String issuingScope,
            List<String> candidateTokens
    ) {
        String sql = """
                select id, patient_id, exact_lookup_token, lookup_key_id, encrypted_source_identifier, status
                from %s.patient_source_reference
                where tenant_id = :tenantId
                  and source_system = :sourceSystem
                  and issuing_scope = :issuingScope
                  and identifier_type = :identifierType
                  and exact_lookup_token in (:candidateTokens)
                order by id
                for update
                """.formatted(schema);

        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("tenantId", tenantId)
                .addValue("sourceSystem", sourceSystem)
                .addValue("issuingScope", issuingScope)
                .addValue("identifierType", IDENTIFIER_TYPE_PATIENT_NO)
                .addValue("candidateTokens", candidateTokens);

        return namedJdbc.query(sql, params, (rs, rowNum) -> new StoredSourceReference(
                rs.getLong("id"),
                rs.getLong("patient_id"),
                rs.getString("exact_lookup_token"),
                rs.getString("lookup_key_id"),
                rs.getBytes("encrypted_source_identifier"),
                rs.getString("status")
        ));
    }

    private List<StoredSourceReference> findNumericEquivalenceMatches(
            String schema,
            long tenantId,
            String sourceSystem,
            String issuingScope,
            List<String> candidateNumericTokens
    ) {
        String sql = """
                select id, patient_id, exact_lookup_token, lookup_key_id, encrypted_source_identifier, status
                from %s.patient_source_reference
                where tenant_id = :tenantId
                  and source_system = :sourceSystem
                  and issuing_scope = :issuingScope
                  and identifier_type = :identifierType
                  and numeric_equivalence_token in (:candidateNumericTokens)
                order by id
                """.formatted(schema);

        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("tenantId", tenantId)
                .addValue("sourceSystem", sourceSystem)
                .addValue("issuingScope", issuingScope)
                .addValue("identifierType", IDENTIFIER_TYPE_PATIENT_NO)
                .addValue("candidateNumericTokens", candidateNumericTokens);

        return namedJdbc.query(sql, params, (rs, rowNum) -> new StoredSourceReference(
                rs.getLong("id"),
                rs.getLong("patient_id"),
                rs.getString("exact_lookup_token"),
                rs.getString("lookup_key_id"),
                rs.getBytes("encrypted_source_identifier"),
                rs.getString("status")
        ));
    }

    private long insertPatient(String schema, long tenantId) {
        String sql = """
                insert into %s.patient (tenant_id, status)
                values (?, 'active')
                returning id
                """.formatted(schema);
        Long patientId = jdbc.queryForObject(sql, Long.class, tenantId);
        return Objects.requireNonNull(patientId, "Failed to generate internal patient ID");
    }

    private long insertSourceReference(
            String schema,
            long tenantId,
            long patientId,
            String sourceSystem,
            String issuingScope,
            KeyedLookupToken activeExact,
            String activeNumericToken,
            EncryptedIdentifier encrypted,
            IdentityProvenance provenance
    ) {
        String sql = """
                insert into %s.patient_source_reference (
                    tenant_id, patient_id, source_system, issuing_scope, identifier_type,
                    exact_lookup_token, lookup_key_id, numeric_equivalence_token,
                    encrypted_source_identifier, encryption_key_id, status,
                    established_by_source_kind, established_by_reference_key,
                    established_by_raw_archive_id, established_by_upload_id, established_by_source_row_number
                )
                values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'active', ?, ?, ?, ?, ?)
                returning id
                """.formatted(schema);

        Long id = jdbc.queryForObject(
                sql,
                Long.class,
                tenantId,
                patientId,
                sourceSystem,
                issuingScope,
                IDENTIFIER_TYPE_PATIENT_NO,
                activeExact.tokenHex(),
                activeExact.keyId(),
                activeNumericToken,
                encrypted == null ? null : encrypted.ciphertext(),
                encrypted == null ? null : encrypted.keyId(),
                provenance.sourceKind().name(),
                provenance.sourceReferenceKey(),
                provenance.rawPayloadArchiveId(),
                provenance.uploadId(),
                provenance.sourceRowNumber()
        );
        return Objects.requireNonNull(id, "Failed to create patient source reference");
    }

    private void updateExistingSourceReference(
            String schema,
            long sourceReferenceId,
            long tenantId,
            KeyedLookupToken activeExact,
            String activeNumericToken,
            boolean keyRotated,
            EncryptedIdentifier newlyEncrypted
    ) {
        if (keyRotated && newlyEncrypted != null) {
            String sql = """
                    update %s.patient_source_reference
                    set exact_lookup_token = ?, lookup_key_id = ?, numeric_equivalence_token = ?,
                        encrypted_source_identifier = ?, encryption_key_id = ?,
                        last_seen_at = now(), updated_at = now()
                    where id = ? and tenant_id = ?
                    """.formatted(schema);
            jdbc.update(sql, activeExact.tokenHex(), activeExact.keyId(), activeNumericToken,
                    newlyEncrypted.ciphertext(), newlyEncrypted.keyId(), sourceReferenceId, tenantId);
            return;
        }

        if (keyRotated) {
            String sql = """
                    update %s.patient_source_reference
                    set exact_lookup_token = ?, lookup_key_id = ?, numeric_equivalence_token = ?,
                        last_seen_at = now(), updated_at = now()
                    where id = ? and tenant_id = ?
                    """.formatted(schema);
            jdbc.update(sql, activeExact.tokenHex(), activeExact.keyId(), activeNumericToken, sourceReferenceId, tenantId);
            return;
        }

        if (newlyEncrypted != null) {
            String sql = """
                    update %s.patient_source_reference
                    set encrypted_source_identifier = ?, encryption_key_id = ?,
                        last_seen_at = now(), updated_at = now()
                    where id = ? and tenant_id = ?
                    """.formatted(schema);
            jdbc.update(sql, newlyEncrypted.ciphertext(), newlyEncrypted.keyId(), sourceReferenceId, tenantId);
            return;
        }

        String sql = """
                update %s.patient_source_reference
                set last_seen_at = now(), updated_at = now()
                where id = ? and tenant_id = ?
                """.formatted(schema);
        jdbc.update(sql, sourceReferenceId, tenantId);
    }

    private void recordProvenance(
            String schema,
            long tenantId,
            long patientId,
            long sourceReferenceId,
            ResolutionOutcome outcome,
            IdentityProvenance provenance
    ) {
        String sql = """
                insert into %s.patient_source_provenance (
                    tenant_id, patient_id, patient_source_reference_id, pharmacy_id,
                    source_kind, source_reference_key, resolution_outcome,
                    raw_payload_archive_id, upload_id, source_row_number
                )
                values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                on conflict (tenant_id, source_kind, source_reference_key) do nothing
                """.formatted(schema);

        jdbc.update(
                sql,
                tenantId,
                patientId,
                sourceReferenceId,
                provenance.pharmacyId(),
                provenance.sourceKind().name(),
                provenance.sourceReferenceKey(),
                outcome.name(),
                provenance.rawPayloadArchiveId(),
                provenance.uploadId(),
                provenance.sourceRowNumber()
        );
    }

    private long recordReviewInSchema(
            String schema,
            long tenantId,
            String sourceSystem,
            String issuingScope,
            IdentityReviewReason reason,
            String exactLookupToken,
            Long candidatePatientId,
            Long conflictingPatientId,
            IdentityProvenance provenance
    ) {
        String sql = """
                insert into %s.patient_identity_review (
                    tenant_id, pharmacy_id, source_system, issuing_scope,
                    source_kind, source_reference_key, reason_code, status,
                    exact_lookup_token, candidate_patient_id, conflicting_patient_id,
                    raw_payload_archive_id, upload_id, source_row_number
                )
                values (?, ?, ?, ?, ?, ?, ?, 'OPEN', ?, ?, ?, ?, ?, ?)
                on conflict (tenant_id, source_kind, source_reference_key, reason_code)
                do update set updated_at = now()
                returning id
                """.formatted(schema);

        Long reviewId = jdbc.queryForObject(
                sql,
                Long.class,
                tenantId,
                provenance.pharmacyId(),
                sourceSystem,
                issuingScope,
                provenance.sourceKind().name(),
                provenance.sourceReferenceKey(),
                reason.name(),
                exactLookupToken,
                candidatePatientId,
                conflictingPatientId,
                provenance.rawPayloadArchiveId(),
                provenance.uploadId(),
                provenance.sourceRowNumber()
        );
        return Objects.requireNonNull(reviewId, "Failed to record patient identity review item");
    }

    private static String normalizeSourceSystem(String sourceSystem) {
        if (sourceSystem == null || sourceSystem.isBlank()) {
            throw new IllegalArgumentException("sourceSystem must not be blank");
        }
        return sourceSystem.strip().toLowerCase(Locale.ROOT);
    }
}
