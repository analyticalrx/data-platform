# Data Platform — Report Processing Directory Structure

**Scope:** Drug Dispensed refactoring (issue #68) and reusable foundation for report processing

This is a focused directory map of the report-upload and processing packages. It is not a complete inventory of the Data Platform repository.

**Legend:** `[NEW]` added during the refactoring; `[REFACTORED]` existing implementation modified; `[EXISTING]` existing file retained; `[REUSED]` existing dependency reused.

## Directory map

```text
data-platform/
├── src/
│   ├── main/
│   │   └── java/com/analyticalrx/dataplatform/
│   │       ├── auth/
│   │       │   └── access/
│   │       │       └── TenantSchemaResolver.java          [REUSED]
│   │       └── reportupload/
│   │           ├── controller/
│   │           │   ├── ReportUploadController.java        [EXISTING]
│   │           │   └── EnabledReportController.java       [EXISTING]
│   │           ├── dto/                                   [EXISTING]
│   │           ├── model/
│   │           │   ├── UploadReceipt.java                 [EXISTING]
│   │           │   ├── UploadStatus.java                  [EXISTING]
│   │           │   ├── ParsedReport.java                  [NEW]
│   │           │   └── ReportDefinition.java              [NEW]
│   │           ├── repository/
│   │           │   ├── UploadReceiptRepository.java       [EXISTING]
│   │           │   ├── JdbcUploadReceiptRepository.java   [EXISTING]
│   │           │   ├── ReportRowRepository.java           [NEW]
│   │           │   └── JdbcReportRowRepository.java       [NEW]
│   │           ├── service/
│   │           │   ├── ReportUploadService.java           [EXISTING]
│   │           │   ├── EnabledReportService.java          [EXISTING]
│   │           │   ├── ReportParser.java                  [NEW]
│   │           │   ├── ReportParsingService.java          [NEW]
│   │           │   └── ReportProcessingService.java       [NEW]
│   │           ├── validation/
│   │           │   ├── FileValidator.java                 [EXISTING]
│   │           │   └── ReportHeaderValidator.java         [NEW]
│   │           ├── storage/
│   │           │   ├── ReportObjectStorage.java           [EXISTING]
│   │           │   ├── S3ReportObjectStorage.java         [EXISTING]
│   │           │   └── S3ClientConfig.java                [EXISTING]
│   │           ├── DrugDispensedWorkflow.java             [REFACTORED]
│   │           ├── ReportUploadWorkflow.java              [EXISTING]
│   │           ├── ReportUploadScheduler.java             [EXISTING]
│   │           ├── ReportUploadConfiguration.java         [EXISTING]
│   │           ├── ReportUploadResult.java                [EXISTING]
│   │           ├── UploadReceipt.java                     [EXISTING]
│   │           ├── UploadReceiptQueueRepository.java      [EXISTING]
│   │           ├── RefillsDueWorkflow.java                [EXISTING]
│   │           └── DailyLogWorkflow.java                  [EXISTING]
│   └── test/
│       └── java/com/analyticalrx/dataplatform/
│           └── reportupload/
│               ├── service/
│               │   ├── ReportParsingServiceTest.java      [NEW]
│               │   └── ReportProcessingServiceTest.java   [NEW]
│               └── repository/
│                   └── JdbcReportRowRepositoryTest.java   [NEW]
└── docs/
    └── report-processing-directory-structure.md          [PROPOSED]
```

## Refactored component responsibilities

| Component | Responsibility |
| --- | --- |
| `ParsedReport` | Immutable parsed headers and rows. |
| `ReportDefinition` | Report type, staging table and source-to-database column mapping. |
| `ReportParser` | Parser interface for loose coupling. |
| `ReportParsingService` | Reusable UTF-8 TSV/TDF parsing implementation. |
| `ReportHeaderValidator` | Stateless header validation utility. |
| `ReportProcessingService` | Shared processing orchestration, column mapping and transaction participation. |
| `ReportRowRepository` | Persistence interface. |
| `JdbcReportRowRepository` | Column discovery, parameterized SQL and row insertion. |
| `DrugDispensedWorkflow` | Thin adapter to the existing scheduler workflow contract. |

## Change summary

| Category | Count |
| --- | ---: |
| New production types | 8 |
| Refactored production classes | 1 |
| New test classes | 3 |
| Total changed Java files | 12 |
| Database schema changes in this refactoring | 0 |
| Changes to scheduler or upload API | 0 |

The map reflects the GitHub main structure and the refactoring files reported in the local Git status. The existing S3 upload, scheduling, receipt handling and tenant resolution remain in place. Issue #69 is a planned consumer of the shared components, not an implemented report in this map.
