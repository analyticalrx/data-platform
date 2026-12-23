package com.analyticalrx.dataplatform.reportupload.model;

import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

public enum ReportDefinition {

    DRUG_DISPENSED(
            "stg_primerx_drug_dispensed",
            sameNameColumns(
                    "BILLINS", "pattype", "RXNO", "NDC", "DATEF",
                    "QUANT", "DAYS", "AMOUNT", "PFEE", "OTHFEE",
                    "OTHAMT", "DISCOUNT", "STAX", "COPAY", "TOTAMT",
                    "COMPOUND", "PHARMACIST", "Technician",
                    "COPAYPAID", "DRGNAME", "DRGMADE", "DRGTYPE",
                    "STRONG", "FORM", "UNITS", "DBrand", "QNTPACK",
                    "UPRICE", "TREFILLS", "NREFILL", "LNAME",
                    "FNAME", "ADDRSTR", "ADDRCT", "ADDRST",
                    "ADDRZP", "PresAddr", "PHONE", "FACILITYCD",
                    "PRESLNM", "PRESFNM", "QTY_ORD", "TotalCost",
                    "GTotRxAmt", "RxPay_Amt", "TotInsAmt",
                    "PatPaidAmt", "PriIns", "SecIns", "TerIns",
                    "PriInsPaid", "SecInsPaid", "TerInsPaid",
                    "BucketName", "Total", "RXCount", "PresPhone",
                    "TotRxAmount", "DrugLotNo", "LotExpiryDate",
                    "CompoundDrgName", "IOUReport", "PAYER_TYPE"
            )
    ),

    RX_FILLED_SUMMARY(
            "stg_primerx_rx_filled_summary",
            sameNameColumns(
                    "Ins",
                    "Rx Count",
                    "Amount",
                    "Copay",
                    "Tot. Pats",
                    "Profit",
                    "SDRA(MFP):$"
            )

    );

    private final String tableName;

    // Database column -> report header
    private final Map<String, String> columnMapping;

    ReportDefinition(
            String tableName,
            Map<String, String> columnMapping) {

        this.tableName = tableName;
        this.columnMapping = Map.copyOf(columnMapping);

        if (Set.copyOf(columnMapping.values()).size()
                != columnMapping.size()) {

            throw new IllegalArgumentException(
                    "Report column mapping must be one-to-one");
        }
    }

    public String reportType() {
        return name();
    }

    public String tableName() {
        return tableName;
    }

    public Set<String> expectedHeaders() {
        return Set.copyOf(columnMapping.values());
    }

    public Set<String> databaseColumns() {
        return columnMapping.keySet();
    }

    public String reportHeaderFor(String databaseColumn) {

        String header = columnMapping.get(databaseColumn);

        if (header == null) {
            throw new IllegalArgumentException(
                    "Database column is not mapped");
        }

        return header;
    }

    private static Map<String, String> sameNameColumns(
            String... headers) {

        return Arrays.stream(headers)
                .collect(Collectors.toUnmodifiableMap(
                        Function.identity(),
                        Function.identity()));
    }
}
