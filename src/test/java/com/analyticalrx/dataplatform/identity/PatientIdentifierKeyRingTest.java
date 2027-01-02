package com.analyticalrx.dataplatform.identity;

import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PatientIdentifierKeyRingTest {

    private static String randomBase64Key() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }

    /**
     * Verifies that lookup (HMAC) keys and retrieval (AES-256-GCM) keys can never share
     * either the same raw secret bytes or the same key ID.
     */
    @Test
    void enforcesSeparateLookupAndEncryptionKeys() {
        String sharedSecret = randomBase64Key();

        assertThrows(IllegalStateException.class, () -> PatientIdentifierKeyRing.fromBase64Secrets(
                "hmac-v1", sharedSecret, Map.of(),
                "enc-v1", sharedSecret, Map.of()
        ));

        assertThrows(IllegalStateException.class, () -> PatientIdentifierKeyRing.fromBase64Secrets(
                "shared-id", randomBase64Key(), Map.of(),
                "shared-id", randomBase64Key(), Map.of()
        ));
    }

    /**
     * Verifies four core cryptographic guarantees:
     * 1. Leading zeros ("123" vs "00123"), tenants, and issuing scopes always produce distinct tokens.
     * 2. After rotating to a new HMAC key (hmac-v2), candidate lookups still match rows written under hmac-v1.
     * 3. Ciphertext encrypted under enc-v1 still decrypts cleanly after rotating to enc-v2.
     * 4. Decrypting ciphertext under a different tenant's AAD fails closed (prevents cross-tenant tampering).
     */
    @Test
    void keepsLeadingZeroAndScopeDifferencesDistinctWhileSupportingKeyRotationAndAadEncryption() {
        String hmacV1 = randomBase64Key();
        String hmacV2 = randomBase64Key();
        String encV1 = randomBase64Key();
        String encV2 = randomBase64Key();

        PatientIdentifierKeyRing initialRing = PatientIdentifierKeyRing.fromBase64Secrets(
                "hmac-v1", hmacV1, Map.of(),
                "enc-v1", encV1, Map.of()
        );

        String token123 = initialRing.computeActiveExactLookupToken(
                1L, "primerx", "installation:pilot:pharmacy:PHARM-001", "PATIENT_NO", "123").tokenHex();
        String token00123 = initialRing.computeActiveExactLookupToken(
                1L, "primerx", "installation:pilot:pharmacy:PHARM-001", "PATIENT_NO", "00123").tokenHex();
        String tokenOtherTenant = initialRing.computeActiveExactLookupToken(
                2L, "primerx", "installation:pilot:pharmacy:PHARM-001", "PATIENT_NO", "123").tokenHex();
        String tokenOtherScope = initialRing.computeActiveExactLookupToken(
                1L, "primerx", "installation:pilot:pharmacy:PHARM-002", "PATIENT_NO", "123").tokenHex();

        assertNotEquals(token123, token00123);
        assertNotEquals(token123, tokenOtherTenant);
        assertNotEquals(token123, tokenOtherScope);

        var encryptedV1 = initialRing.encryptOriginalIdentifier(
                1L, "primerx", "installation:pilot:pharmacy:PHARM-001", "PATIENT_NO", "00123");

        PatientIdentifierKeyRing rotatedRing = PatientIdentifierKeyRing.fromBase64Secrets(
                "hmac-v2", hmacV2, Map.of("hmac-v1", hmacV1),
                "enc-v2", encV2, Map.of("enc-v1", encV1)
        );

        List<String> candidateTokens = rotatedRing.computeCandidateExactLookupTokens(
                        1L, "primerx", "installation:pilot:pharmacy:PHARM-001", "PATIENT_NO", "123")
                .stream()
                .map(PatientIdentifierKeyRing.KeyedLookupToken::tokenHex)
                .toList();
        assertEquals(2, candidateTokens.size());
        assertTrue(candidateTokens.contains(token123));

        assertEquals("00123", rotatedRing.decryptOriginalIdentifier(
                encryptedV1.keyId(),
                encryptedV1.ciphertext(),
                1L,
                "primerx",
                "installation:pilot:pharmacy:PHARM-001",
                "PATIENT_NO"
        ));

        // Wrong tenant in AAD must fail GCM tag verification.
        assertThrows(IllegalStateException.class, () -> rotatedRing.decryptOriginalIdentifier(
                encryptedV1.keyId(),
                encryptedV1.ciphertext(),
                2L,
                "primerx",
                "installation:pilot:pharmacy:PHARM-001",
                "PATIENT_NO"
        ));
    }
}
