package com.analyticalrx.dataplatform.reportupload;

import com.analyticalrx.dataplatform.auth.access.TenantSchemaResolver;
import com.analyticalrx.dataplatform.identity.IdentityProvenance;
import com.analyticalrx.dataplatform.identity.PatientIdentityResolver;
import com.analyticalrx.dataplatform.identity.PatientResolutionResult;
import com.analyticalrx.dataplatform.identity.RefillCycleMapping;
import com.analyticalrx.dataplatform.identity.SourceIdentifierParser;
import com.analyticalrx.dataplatform.identity.SourceIdentifierParser.ParsedIdentifier;
import com.analyticalrx.dataplatform.identity.SourceIntegrationConfig;
import com.analyticalrx.dataplatform.identity.SourceIntegrationConfigRepository;
import com.analyticalrx.dataplatform.identity.SourceRxReferenceResolver;
import com.analyticalrx.dataplatform.identity.SourceRxReferenceResolver.RxFillResolutionResult;
import com.analyticalrx.dataplatform.webhook.V2PatientIdentityService;
import com.analyticalrx.dataplatform.webhook.V2SourceRxReferenceService;
import org.apache.commons.csv.CSVException;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;
import org.apache.commons.csv.DuplicateHeaderMode;
import org.apache.commons.io.input.BOMInputStream;
import org.apache.commons.io.input.CloseShieldInputStream;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

@Component
public class RefillsDueWorkflow implements ReportUploadWorkflow {

    private static final String SOURCE_SYSTEM_PRIMERX = "primerx";
    private static final Set<String> REQUIRED_HEADERS = Set.of("NDC", "RefDuedate", "Quant", "DAYS");
    private static final Pattern NDC = Pattern.compile("[0-9]{11}");
    private static final Pattern QUANTITY = Pattern.compile("[0-9]{1,9}(?:\\.[0-9]{1,3})?");
    private static final DateTimeFormatter EXPORT_DATE_FORMAT = DateTimeFormatter.ofPattern("MM/dd/uuuu", Locale.ROOT)
            .withResolverStyle(ResolverStyle.STRICT);
    private static final CSVFormat REFILLS_DUE_FORMAT = CSVFormat.TDF.builder()
            .setHeader()
            .setSkipHeaderRecord(true)
            .setAllowMissingColumnNames(false)
            .setDuplicateHeaderMode(DuplicateHeaderMode.DISALLOW)
            .setTrim(true)
            .get();

    private record PharmacyRecord(long id, String sourcePharmacyId) {
    }

    private record ParsedReport(
            boolean hasPatientNoHeader,
            boolean hasRxHeaders,
            List<RefillRow> rows
    ) {
    }

    private final JdbcTemplate jdbc;
    private final TenantSchemaResolver tenantSchemas;
    private final SourceIntegrationConfigRepository integrationConfigs;
    private final PatientIdentityResolver patientResolver;
    private final SourceRxReferenceResolver sourceRxResolver;
    private final V2PatientIdentityService v2PatientService;
    private final V2SourceRxReferenceService v2SourceRxService;
    private final boolean v2Enabled;

    public RefillsDueWorkflow(JdbcTemplate jdbc, TenantSchemaResolver tenantSchemas) {
        this(jdbc, tenantSchemas, null, null, null, null, null, false);
    }

    public RefillsDueWorkflow(
            JdbcTemplate jdbc,
            TenantSchemaResolver tenantSchemas,
            SourceIntegrationConfigRepository integrationConfigs,
            PatientIdentityResolver patientResolver,
            SourceRxReferenceResolver sourceRxResolver
    ) {
        this(jdbc, tenantSchemas, integrationConfigs, patientResolver, sourceRxResolver, null, null, false);
    }

    @Autowired
    public RefillsDueWorkflow(
            @Qualifier("ingestionJdbcTemplate") JdbcTemplate jdbc,
            TenantSchemaResolver tenantSchemas,
            SourceIntegrationConfigRepository integrationConfigs,
            PatientIdentityResolver patientResolver,
            SourceRxReferenceResolver sourceRxResolver,
            V2PatientIdentityService v2PatientService,
            V2SourceRxReferenceService v2SourceRxService,
            @Value("${app.schema.v2-enabled:true}") boolean v2Enabled
    ) {
        this.jdbc = jdbc;
        this.tenantSchemas = tenantSchemas;
        this.integrationConfigs = integrationConfigs;
        this.patientResolver = patientResolver;
        this.sourceRxResolver = sourceRxResolver;
        this.v2PatientService = v2PatientService;
        this.v2SourceRxService = v2SourceRxService;
        this.v2Enabled = v2Enabled;
    }

    @Override
    public String reportType() {
        return "REFILLS_DUE";
    }

    /**
     * Parses a PrimeRx {@code REFILLS_DUE} tab-delimited export, resolves each row's patient
     * identity and (when refill cycle mapping is confirmed) verified fill token through the shared
     * V2 RLS identity services, and persists staged rows in the scheduler's transaction.
     */
    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public ReportUploadResult process(UploadReceipt receipt, InputStream report) throws IOException {
        ParsedReport parsedReport;
        try {
            parsedReport = readRows(report);
        } catch (InvalidReport invalid) {
            return new ReportUploadResult.Rejected(invalid.code);
        }

        String stagingSchema = tenantSchemas.findActiveSchemaName(receipt.tenantId());
        boolean useV2 = v2Enabled && v2PatientService != null && v2SourceRxService != null;

        if (integrationConfigs == null || (!useV2 && (patientResolver == null || sourceRxResolver == null))) {
            return insertLegacyStagingRows(stagingSchema, receipt, parsedReport.rows());
        }

        if (useV2) {
            jdbc.queryForObject(
                    "select set_config('app.tenant_id', ?, true)",
                    String.class,
                    Long.toString(receipt.tenantId())
            );
        }

        String pharmacySchema = useV2 ? "app" : stagingSchema;
        PharmacyRecord pharmacy = loadActivePharmacy(pharmacySchema, receipt.tenantId(), receipt.pharmacyKey());
        if (pharmacy == null) {
            return new ReportUploadResult.Rejected(ReportUploadResult.ErrorCode.INVALID_REPORT_DATA);
        }

        Optional<SourceIntegrationConfig> configOpt = integrationConfigs.findActiveForPharmacy(
                receipt.tenantId(), SOURCE_SYSTEM_PRIMERX, receipt.pharmacyKey());
        String issuingScope = configOpt
                .map(cfg -> cfg.resolveIssuingScope(receipt.pharmacyKey()))
                .orElse(null);
        boolean storeEncrypted = configOpt.map(SourceIntegrationConfig::storeEncryptedPatientId).orElse(false);
        RefillCycleMapping cycleMapping = configOpt
                .map(SourceIntegrationConfig::refillCycleMapping)
                .orElse(RefillCycleMapping.UNCONFIRMED);

        String insertSql = """
                insert into %s.stg_primerx_refills_due (
                    upload_id, source_row_number, tenant_id, pharmacy_key,
                    ndc, refill_due_at, quantity, days_supply,
                    reported_due_date, verified_fill_reference_token,
                    patient_id, patient_resolution_status, fill_reconciliation_status
                )
                values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """.formatted(stagingSchema);

        for (RefillRow row : parsedReport.rows()) {
            IdentityProvenance provenance = IdentityProvenance.forReportRow(
                    receipt.uploadId(), row.sourceRowNumber(), pharmacy.id());

            Long resolvedPatientId = null;
            String patientStatus = "NOT_PROVIDED";

            if (parsedReport.hasPatientNoHeader()) {
                PatientResolutionResult patientResult = useV2
                        ? v2PatientService.resolvePatientNumber(
                        receipt.tenantId(),
                        SOURCE_SYSTEM_PRIMERX,
                        issuingScope,
                        storeEncrypted,
                        row.patientNumber(),
                        provenance)
                        : patientResolver.resolvePatientNumber(
                        receipt.tenantId(),
                        SOURCE_SYSTEM_PRIMERX,
                        issuingScope,
                        storeEncrypted,
                        row.patientNumber(),
                        provenance);
                if (patientResult instanceof PatientResolutionResult.Resolved resolved) {
                    resolvedPatientId = resolved.patientId();
                    patientStatus = "RESOLVED";
                } else {
                    patientStatus = "NEEDS_REVIEW";
                }
            }

            String verifiedFillToken = null;
            String fillStatus = "NOT_PROVIDED";

            if (parsedReport.hasRxHeaders()) {
                if (cycleMapping == RefillCycleMapping.UNCONFIRMED || issuingScope == null) {
                    fillStatus = "UNCONFIRMED_CYCLE_MAPPING";
                } else if ("NEEDS_REVIEW".equals(patientStatus)) {
                    fillStatus = "NEEDS_REVIEW";
                } else {
                    ParsedIdentifier targetRefillNo = SourceRxReferenceResolver.computeReportTargetRefillNumber(
                            cycleMapping, row.refillNumber());
                    String resolvedSourcePharmacyId = pharmacy.sourcePharmacyId() != null
                            ? pharmacy.sourcePharmacyId()
                            : receipt.pharmacyKey();
                    RxFillResolutionResult rxResult = useV2
                            ? v2SourceRxService.resolveFillReference(
                            receipt.tenantId(),
                            pharmacy.id(),
                            resolvedSourcePharmacyId,
                            SOURCE_SYSTEM_PRIMERX,
                            issuingScope,
                            row.rxNumber(),
                            targetRefillNo,
                            resolvedPatientId,
                            provenance)
                            : sourceRxResolver.resolveFillReference(
                            receipt.tenantId(),
                            pharmacy.id(),
                            resolvedSourcePharmacyId,
                            SOURCE_SYSTEM_PRIMERX,
                            issuingScope,
                            row.rxNumber(),
                            targetRefillNo,
                            resolvedPatientId,
                            provenance);
                    if (rxResult instanceof RxFillResolutionResult.Linked linked) {
                        verifiedFillToken = linked.fillReferenceToken();
                        fillStatus = "LINKED";
                    } else if (rxResult instanceof RxFillResolutionResult.NeedsReview) {
                        fillStatus = "NEEDS_REVIEW";
                    }
                }
            }

            int inserted = jdbc.update(
                    insertSql,
                    receipt.uploadId(),
                    row.sourceRowNumber(),
                    receipt.tenantId(),
                    receipt.pharmacyKey(),
                    row.ndc(),
                    row.dueAt(),
                    row.quantity(),
                    row.daysSupply(),
                    row.reportedDueDate(),
                    verifiedFillToken,
                    resolvedPatientId,
                    patientStatus,
                    fillStatus
            );
            if (inserted != 1) {
                throw new IllegalStateException("Could not insert Refills Due row " + row.sourceRowNumber());
            }
        }

        return new ReportUploadResult.Processed(parsedReport.rows().size());
    }

    /** Legacy fallback path used by unit tests when identity resolution services are not wired. */
    private ReportUploadResult insertLegacyStagingRows(
            String schema,
            UploadReceipt receipt,
            List<RefillRow> rows
    ) {
        String sql = """
                insert into %s.stg_primerx_refills_due
                    (upload_id, source_row_number, tenant_id, pharmacy_key, ndc, refill_due_at, quantity, days_supply,
                     reported_due_date)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """.formatted(schema);

        for (RefillRow row : rows) {
            int inserted = jdbc.update(sql, receipt.uploadId(), row.sourceRowNumber(),
                    receipt.tenantId(), receipt.pharmacyKey(), row.ndc(), row.dueAt(), row.quantity(), row.daysSupply(),
                    row.reportedDueDate());
            if (inserted != 1) {
                throw new IllegalStateException("Could not insert Refills Due row " + row.sourceRowNumber());
            }
        }
        return new ReportUploadResult.Processed(rows.size());
    }

    /** Looks up the active pharmacy row in app.pharmacy (V2) or tenant schema (legacy). */
    private PharmacyRecord loadActivePharmacy(String schema, long tenantId, String pharmacyKey) {
        String sql = """
                select id, source_pharmacy_id
                from %s.pharmacy
                where tenant_id = ? and pharmacy_key = ? and status = 'active'
                """.formatted(schema);
        List<PharmacyRecord> matches = jdbc.query(
                sql,
                (rs, rowNum) -> new PharmacyRecord(rs.getLong("id"), rs.getString("source_pharmacy_id")),
                tenantId,
                pharmacyKey
        );
        return matches.isEmpty() ? null : matches.getFirst();
    }

    /** Validates required TSV headers and parses every row from the S3 stream without closing the stream. */
    private static ParsedReport readRows(InputStream report) throws IOException {
        // The scheduler owns the S3 stream. The reader only closes its parsing wrappers.
        InputStream input = BOMInputStream.builder()
                .setInputStream(CloseShieldInputStream.wrap(report))
                .get();
        try (CSVParser parser = REFILLS_DUE_FORMAT.parse(new InputStreamReader(input, StandardCharsets.UTF_8.newDecoder()))) {
            Set<String> headers = new HashSet<>(parser.getHeaderNames());
            if (!headers.containsAll(REQUIRED_HEADERS)) {
                throw new InvalidReport(ReportUploadResult.ErrorCode.INVALID_LAYOUT);
            }

            boolean hasPatientNo = headers.contains("PATIENTNO");
            boolean hasRxHeaders = headers.contains("RXNO") || headers.contains("NREFILL");

            List<RefillRow> rows = new ArrayList<>();
            for (CSVRecord record : parser) {
                if (!record.isConsistent()) {
                    throw new InvalidReport(ReportUploadResult.ErrorCode.INVALID_LAYOUT);
                }
                rows.add(readRow(record, rows.size() + 1L, headers));
            }
            return new ParsedReport(hasPatientNo, hasRxHeaders, rows);
        } catch (CSVException | CharacterCodingException | IllegalArgumentException invalid) {
            throw new InvalidReport(ReportUploadResult.ErrorCode.INVALID_LAYOUT);
        } catch (UncheckedIOException failure) {
            IOException cause = failure.getCause();
            if (cause instanceof CSVException || cause instanceof CharacterCodingException) {
                throw new InvalidReport(ReportUploadResult.ErrorCode.INVALID_LAYOUT);
            }
            throw cause;
        }
    }

    private static RefillRow readRow(CSVRecord record, long sourceRowNumber, Set<String> headers) {
        String ndc = record.get("NDC");
        String quantityText = record.get("Quant");
        if (!NDC.matcher(ndc).matches() || !QUANTITY.matcher(quantityText).matches()) {
            throw new InvalidReport(ReportUploadResult.ErrorCode.INVALID_REPORT_DATA);
        }

        try {
            String dueDateValue = record.get("RefDuedate");
            LocalDate reportedDueDate = dueDateValue.contains("/") ? LocalDate.parse(dueDateValue, EXPORT_DATE_FORMAT) : null;
            OffsetDateTime dueAt = reportedDueDate == null
                    ? OffsetDateTime.parse(dueDateValue)
                    : reportedDueDate.atStartOfDay().atOffset(ZoneOffset.UTC);
            BigDecimal quantity = new BigDecimal(quantityText);
            int daysSupply = Integer.parseInt(record.get("DAYS"));
            if (quantity.signum() <= 0 || daysSupply < 0) {
                throw new InvalidReport(ReportUploadResult.ErrorCode.INVALID_REPORT_DATA);
            }

            ParsedIdentifier patientNumber = headers.contains("PATIENTNO")
                    ? SourceIdentifierParser.fromReportCell(record.get("PATIENTNO"))
                    : new ParsedIdentifier.Missing();
            ParsedIdentifier rxNumber = headers.contains("RXNO")
                    ? SourceIdentifierParser.fromReportCell(record.get("RXNO"))
                    : new ParsedIdentifier.Missing();
            ParsedIdentifier refillNumber = headers.contains("NREFILL")
                    ? SourceIdentifierParser.fromReportCell(record.get("NREFILL"))
                    : new ParsedIdentifier.Missing();

            return new RefillRow(
                    sourceRowNumber,
                    ndc,
                    dueAt,
                    quantity,
                    daysSupply,
                    reportedDueDate,
                    patientNumber,
                    rxNumber,
                    refillNumber
            );
        } catch (DateTimeParseException | NumberFormatException invalid) {
            throw new InvalidReport(ReportUploadResult.ErrorCode.INVALID_REPORT_DATA);
        }
    }

    private record RefillRow(
            long sourceRowNumber,
            String ndc,
            OffsetDateTime dueAt,
            BigDecimal quantity,
            int daysSupply,
            LocalDate reportedDueDate,
            ParsedIdentifier patientNumber,
            ParsedIdentifier rxNumber,
            ParsedIdentifier refillNumber
    ) {
    }

    private static final class InvalidReport extends RuntimeException {
        private final ReportUploadResult.ErrorCode code;

        private InvalidReport(ReportUploadResult.ErrorCode code) {
            this.code = code;
        }
    }
}
