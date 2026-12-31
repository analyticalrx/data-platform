package com.analyticalrx.dataplatform.identity;

public record SourceIntegrationConfig(
        long id,
        String integrationKey,
        long tenantId,
        String sourceSystem,
        String installationKey,
        String pharmacyKey,
        PatientNumberingScope patientNumberingScope,
        RefillCycleMapping refillCycleMapping,
        boolean storeEncryptedPatientId
) {
    public String resolveIssuingScope(String effectivePharmacyKey) {
        if (patientNumberingScope == PatientNumberingScope.INSTALLATION) {
            return "installation:" + installationKey;
        }
        if (effectivePharmacyKey == null || effectivePharmacyKey.isBlank()) {
            return null;
        }
        return "installation:" + installationKey + ":pharmacy:" + effectivePharmacyKey;
    }
}
