package com.analyticalrx.dataplatform.reportupload;

public record RxFilledSummaryRow(
        long sourceRowNumber,
        String insurance,
        String rxCount,
        String amount,
        String copay,
        String totalPatients,
        String profit,
        String sdraMfp
) {
}
