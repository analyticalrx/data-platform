package com.analyticalrx.dataplatform.identity;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Separates keyed exact-match HMAC lookup tokens from optional AES-256-GCM encryption of
 * original upstream patient identifiers, with versioned keyrings for zero-duplicate key rotation.
 */
@Component
public class PatientIdentifierKeyRing {

    private static final String HMAC_ALGORITHM = "HmacSHA256";
    private static final String AES_ALGORITHM = "AES";
    private static final String AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding";
    private static final int MIN_KEY_BYTES = 32;
    private static final int GCM_IV_BYTES = 12;
    private static final int GCM_TAG_BITS = 128;
    private static final byte CIPHERTEXT_FORMAT_VERSION = 1;

    public record KeyedLookupToken(String keyId, String tokenHex, boolean activeKey) {
    }

    public record EncryptedIdentifier(String keyId, byte[] ciphertext) {
    }

    private final String activeLookupKeyId;
    private final Map<String, byte[]> lookupKeysById;
    private final String activeEncryptionKeyId;
    private final Map<String, byte[]> encryptionKeysById;
    private final SecureRandom secureRandom = new SecureRandom();

    /**
     * Loads the active and previous HMAC lookup keys and optional AES-256-GCM encryption keys
     * from Spring configuration, then verifies that lookup and encryption never share key material.
     */
    public PatientIdentifierKeyRing(
            @Value("${app.patient-identity.lookup-key-id:hmac-v1}") String activeLookupKeyId,
            @Value("${app.patient-identity.lookup-secret:}") String activeLookupSecretBase64,
            @Value("${app.patient-identity.previous-lookup-keys:}") String previousLookupKeysSpec,
            @Value("${app.patient-identity.encryption-key-id:enc-v1}") String activeEncryptionKeyId,
            @Value("${app.patient-identity.encryption-secret:}") String activeEncryptionSecretBase64,
            @Value("${app.patient-identity.previous-encryption-keys:}") String previousEncryptionKeysSpec
    ) {
        this.activeLookupKeyId = normalizeKeyId(activeLookupKeyId, "lookup-key-id");
        this.lookupKeysById = parseKeyRing(this.activeLookupKeyId, activeLookupSecretBase64, previousLookupKeysSpec, "lookup");

        this.activeEncryptionKeyId = normalizeKeyId(activeEncryptionKeyId, "encryption-key-id");
        this.encryptionKeysById = parseKeyRing(
                this.activeEncryptionKeyId, activeEncryptionSecretBase64, previousEncryptionKeysSpec, "encryption");

        verifyLookupAndEncryptionKeySeparation();
    }

    /**
     * Convenience factory for tests and programmatic callers that already hold Base64-encoded
     * lookup and encryption secrets in memory instead of Spring property strings.
     */
    public static PatientIdentifierKeyRing fromBase64Secrets(
            String activeLookupKeyId,
            String activeLookupSecretBase64,
            Map<String, String> previousLookupSecretsBase64,
            String activeEncryptionKeyId,
            String activeEncryptionSecretBase64,
            Map<String, String> previousEncryptionSecretsBase64
    ) {
        return new PatientIdentifierKeyRing(
                activeLookupKeyId,
                activeLookupSecretBase64,
                encodeKeySpec(previousLookupSecretsBase64),
                activeEncryptionKeyId,
                activeEncryptionSecretBase64 == null ? "" : activeEncryptionSecretBase64,
                encodeKeySpec(previousEncryptionSecretsBase64)
        );
    }

    /** Returns true when at least one active HMAC lookup key is loaded. */
    public boolean isLookupConfigured() {
        return !lookupKeysById.isEmpty();
    }

    /** Returns true when at least one active AES-256-GCM encryption key is loaded. */
    public boolean isEncryptionConfigured() {
        return !encryptionKeysById.isEmpty();
    }

    /**
     * Computes a deterministic HMAC-SHA256 lookup token for an exact vendor patient ID
     * (preserving leading zeros) using the currently active lookup key.
     * Used when inserting new patient mappings so raw vendor IDs never sit in plaintext indexes.
     */
    public KeyedLookupToken computeActiveExactLookupToken(
            long tenantId,
            String sourceSystem,
            String issuingScope,
            String identifierType,
            String exactIdentifier
    ) {
        requireLookupConfigured();
        byte[] message = buildCanonicalMessage(tenantId, sourceSystem, issuingScope, identifierType, "EXACT", exactIdentifier);
        byte[] activeSecret = lookupKeysById.get(activeLookupKeyId);
        return new KeyedLookupToken(activeLookupKeyId, hmacSha256Hex(activeSecret, message), true);
    }

    /**
     * Computes exact-match lookup tokens across the active key and all previous rotated keys.
     * Querying with all candidate tokens lets us find an existing patient after a key rotation
     * without creating duplicates or re-encrypting the entire table during downtime.
     */
    public List<KeyedLookupToken> computeCandidateExactLookupTokens(
            long tenantId,
            String sourceSystem,
            String issuingScope,
            String identifierType,
            String exactIdentifier
    ) {
        requireLookupConfigured();
        byte[] message = buildCanonicalMessage(tenantId, sourceSystem, issuingScope, identifierType, "EXACT", exactIdentifier);
        List<KeyedLookupToken> candidates = new ArrayList<>(lookupKeysById.size());
        for (Map.Entry<String, byte[]> entry : lookupKeysById.entrySet()) {
            boolean isActive = entry.getKey().equals(activeLookupKeyId);
            candidates.add(new KeyedLookupToken(entry.getKey(), hmacSha256Hex(entry.getValue(), message), isActive));
        }
        return candidates;
    }

    /**
     * Computes an active-key HMAC token over the leading-zero-stripped numeric form of an ID
     * (e.g., "00123" -> "123"). Used only to detect potential leading-zero conflicts for manual
     * review — never to auto-merge two patients.
     */
    public KeyedLookupToken computeActiveNumericEquivalenceToken(
            long tenantId,
            String sourceSystem,
            String issuingScope,
            String identifierType,
            String canonicalDigits
    ) {
        requireLookupConfigured();
        byte[] message = buildCanonicalMessage(
                tenantId, sourceSystem, issuingScope, identifierType, "NUMERIC_EQUIV", canonicalDigits);
        byte[] activeSecret = lookupKeysById.get(activeLookupKeyId);
        return new KeyedLookupToken(activeLookupKeyId, hmacSha256Hex(activeSecret, message), true);
    }

    /**
     * Computes leading-zero-stripped numeric equivalence tokens across all active and previous
     * lookup keys so leading-zero conflicts are still caught across key rotations.
     */
    public List<String> computeCandidateNumericEquivalenceTokens(
            long tenantId,
            String sourceSystem,
            String issuingScope,
            String identifierType,
            String canonicalDigits
    ) {
        requireLookupConfigured();
        byte[] message = buildCanonicalMessage(
                tenantId, sourceSystem, issuingScope, identifierType, "NUMERIC_EQUIV", canonicalDigits);
        List<String> tokens = new ArrayList<>(lookupKeysById.size());
        for (byte[] secret : lookupKeysById.values()) {
            tokens.add(hmacSha256Hex(secret, message));
        }
        return tokens;
    }

    /**
     * Encrypts the raw vendor patient ID with AES-256-GCM using a fresh 12-byte random IV and
     * binds the ciphertext to tenant/source/scope/type via GCM Associated Authenticated Data (AAD).
     * Packed byte layout: [1-byte version][12-byte IV][ciphertext + 16-byte GCM auth tag].
     */
    public EncryptedIdentifier encryptOriginalIdentifier(
            long tenantId,
            String sourceSystem,
            String issuingScope,
            String identifierType,
            String exactIdentifier
    ) {
        if (encryptionKeysById.isEmpty()) {
            throw new IllegalStateException("Patient identifier encryption key is required when retrieval storage is enabled");
        }

        byte[] activeKey = encryptionKeysById.get(activeEncryptionKeyId);
        byte[] iv = new byte[GCM_IV_BYTES];
        secureRandom.nextBytes(iv);
        byte[] aad = buildAssociatedData(tenantId, sourceSystem, issuingScope, identifierType);

        try {
            Cipher cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(activeKey, AES_ALGORITHM), new GCMParameterSpec(GCM_TAG_BITS, iv));
            cipher.updateAAD(aad);
            byte[] encrypted = cipher.doFinal(exactIdentifier.getBytes(StandardCharsets.UTF_8));

            ByteBuffer packed = ByteBuffer.allocate(1 + GCM_IV_BYTES + encrypted.length);
            packed.put(CIPHERTEXT_FORMAT_VERSION);
            packed.put(iv);
            packed.put(encrypted);
            return new EncryptedIdentifier(activeEncryptionKeyId, packed.array());
        } catch (GeneralSecurityException error) {
            throw new IllegalStateException("Could not encrypt patient source identifier", error);
        }
    }

    /**
     * Decrypts a previously packed AES-256-GCM identifier using the recorded key ID and verifies
     * that the caller's tenant/source/scope/type matches the AAD bound at encryption time.
     * Fails closed if the ciphertext was tampered with or moved across tenants/scopes.
     */
    public String decryptOriginalIdentifier(
            String encryptionKeyId,
            byte[] packedCiphertext,
            long tenantId,
            String sourceSystem,
            String issuingScope,
            String identifierType
    ) {
        if (packedCiphertext == null || packedCiphertext.length <= 1 + GCM_IV_BYTES) {
            throw new IllegalArgumentException("Encrypted identifier payload is missing or truncated");
        }
        byte[] keyBytes = encryptionKeysById.get(encryptionKeyId);
        if (keyBytes == null) {
            throw new IllegalStateException("Unknown patient identifier encryption key ID: " + encryptionKeyId);
        }
        if (packedCiphertext[0] != CIPHERTEXT_FORMAT_VERSION) {
            throw new IllegalArgumentException("Unsupported encrypted identifier format version");
        }

        byte[] iv = Arrays.copyOfRange(packedCiphertext, 1, 1 + GCM_IV_BYTES);
        byte[] ciphertext = Arrays.copyOfRange(packedCiphertext, 1 + GCM_IV_BYTES, packedCiphertext.length);
        byte[] aad = buildAssociatedData(tenantId, sourceSystem, issuingScope, identifierType);

        try {
            Cipher cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(keyBytes, AES_ALGORITHM), new GCMParameterSpec(GCM_TAG_BITS, iv));
            cipher.updateAAD(aad);
            byte[] plaintext = cipher.doFinal(ciphertext);
            return new String(plaintext, StandardCharsets.UTF_8);
        } catch (GeneralSecurityException error) {
            throw new IllegalStateException("Could not decrypt patient source identifier", error);
        }
    }

    /** Fails fast if a lookup token is requested when no HMAC lookup key was configured. */
    private void requireLookupConfigured() {
        if (lookupKeysById.isEmpty()) {
            throw new IllegalStateException("Patient identity lookup key is not configured");
        }
    }

    /**
     * Enforces cryptographic separation between lookup (HMAC) keys and retrieval (AES-GCM) keys:
     * neither their key IDs nor their raw secret bytes may overlap.
     */
    private void verifyLookupAndEncryptionKeySeparation() {
        if (lookupKeysById.isEmpty() || encryptionKeysById.isEmpty()) {
            return;
        }
        for (String lookupId : lookupKeysById.keySet()) {
            if (encryptionKeysById.containsKey(lookupId)) {
                throw new IllegalStateException("Lookup and encryption key IDs must be distinct");
            }
        }
        for (byte[] lookupSecret : lookupKeysById.values()) {
            for (byte[] encryptionSecret : encryptionKeysById.values()) {
                if (MessageDigest.isEqual(lookupSecret, encryptionSecret)) {
                    throw new IllegalStateException("Lookup and encryption keys must use separate key material");
                }
            }
        }
    }

    /**
     * Serializes the tenant, source system, issuing scope, identifier type, token kind, and value
     * into a length-prefixed canonical string so field boundaries can never collide
     * (e.g., scope="a|b" vs type="c") and tokens are strictly scoped to one tenant.
     */
    private static byte[] buildCanonicalMessage(
            long tenantId,
            String sourceSystem,
            String issuingScope,
            String identifierType,
            String tokenKind,
            String value
    ) {
        String normalizedSystem = sourceSystem.strip().toLowerCase(Locale.ROOT);
        String normalizedScope = issuingScope.strip();
        String normalizedType = identifierType.strip();

        StringBuilder encoded = new StringBuilder(160);
        encoded.append("arx-patient-id-v1|tenant=").append(tenantId);
        appendLengthPrefixedField(encoded, "system", normalizedSystem);
        appendLengthPrefixedField(encoded, "scope", normalizedScope);
        appendLengthPrefixedField(encoded, "type", normalizedType);
        appendLengthPrefixedField(encoded, "kind", tokenKind);
        appendLengthPrefixedField(encoded, "value", value);
        return encoded.toString().getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Builds the GCM Associated Authenticated Data (AAD) that binds encrypted vendor IDs
     * to their exact tenant, source system, issuing scope, and identifier type.
     */
    private static byte[] buildAssociatedData(
            long tenantId,
            String sourceSystem,
            String issuingScope,
            String identifierType
    ) {
        return buildCanonicalMessage(tenantId, sourceSystem, issuingScope, identifierType, "AAD", "");
    }

    /** Appends a single UTF-8 byte-length-prefixed field to prevent delimiter injection. */
    private static void appendLengthPrefixedField(StringBuilder target, String label, String value) {
        byte[] utf8 = value.getBytes(StandardCharsets.UTF_8);
        target.append('|').append(label).append('=').append(utf8.length).append(':').append(value);
    }

    /** Computes an HmacSHA256 digest over the canonical message and returns lowercase hex. */
    private static String hmacSha256Hex(byte[] secret, byte[] message) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(new SecretKeySpec(secret, HMAC_ALGORITHM));
            return HexFormat.of().formatHex(mac.doFinal(message));
        } catch (GeneralSecurityException error) {
            throw new IllegalStateException("Could not compute HMAC-SHA256 lookup token", error);
        }
    }

    /**
     * Parses an active key plus optional comma-separated "keyId:base64Secret" rotated keys into
     * an immutable map, rejecting duplicate IDs or undersized key material.
     */
    private static Map<String, byte[]> parseKeyRing(
            String activeKeyId,
            String activeSecretBase64,
            String previousKeysSpec,
            String purpose
    ) {
        Map<String, byte[]> keys = new LinkedHashMap<>();
        if (activeSecretBase64 == null || activeSecretBase64.isBlank()) {
            if (previousKeysSpec != null && !previousKeysSpec.isBlank()) {
                throw new IllegalStateException("Cannot configure previous " + purpose + " keys without an active key");
            }
            return Map.of();
        }

        keys.put(activeKeyId, decodeKeyMaterial(activeSecretBase64, purpose + " key " + activeKeyId, false));

        if (previousKeysSpec != null && !previousKeysSpec.isBlank()) {
            for (String entry : previousKeysSpec.split(",")) {
                String trimmed = entry.strip();
                if (trimmed.isEmpty()) {
                    continue;
                }
                int separator = trimmed.indexOf(':');
                if (separator <= 0 || separator == trimmed.length() - 1) {
                    throw new IllegalArgumentException("Invalid previous " + purpose + " key entry format; expected keyId:base64Secret");
                }
                String keyId = normalizeKeyId(trimmed.substring(0, separator), "previous " + purpose + " keyId");
                if (keys.containsKey(keyId)) {
                    throw new IllegalArgumentException("Duplicate " + purpose + " key ID: " + keyId);
                }
                byte[] secret = decodeKeyMaterial(
                        trimmed.substring(separator + 1), purpose + " key " + keyId, "encryption".equals(purpose));
                keys.put(keyId, secret);
            }
        }

        if ("encryption".equals(purpose)) {
            byte[] activeBytes = keys.get(activeKeyId);
            if (activeBytes.length != 32) {
                throw new IllegalArgumentException("AES-256-GCM encryption key " + activeKeyId + " must be exactly 32 bytes");
            }
        }
        return Map.copyOf(keys);
    }

    /** Decodes a Base64 secret and enforces minimum 256-bit (32-byte) key strength. */
    private static byte[] decodeKeyMaterial(String base64, String label, boolean requireExact256Bit) {
        byte[] decoded;
        try {
            decoded = Base64.getDecoder().decode(base64.strip());
        } catch (IllegalArgumentException invalidBase64) {
            throw new IllegalArgumentException("Invalid Base64 secret for " + label);
        }
        if (requireExact256Bit && decoded.length != 32) {
            throw new IllegalArgumentException(label + " must decode to exactly 32 bytes");
        }
        if (decoded.length < MIN_KEY_BYTES) {
            throw new IllegalArgumentException(label + " must decode to at least " + MIN_KEY_BYTES + " bytes");
        }
        return decoded;
    }

    /** Trims a key ID and rejects blank values. */
    private static String normalizeKeyId(String keyId, String label) {
        if (keyId == null || keyId.isBlank()) {
            throw new IllegalArgumentException(label + " must not be blank");
        }
        return keyId.strip();
    }

    /** Formats a map of previous keys into the comma-separated "keyId:secret" property syntax. */
    private static String encodeKeySpec(Map<String, String> keys) {
        if (keys == null || keys.isEmpty()) {
            return "";
        }
        List<String> parts = new ArrayList<>(keys.size());
        for (Map.Entry<String, String> entry : keys.entrySet()) {
            parts.add(entry.getKey() + ":" + entry.getValue());
        }
        return String.join(",", parts);
    }
}
