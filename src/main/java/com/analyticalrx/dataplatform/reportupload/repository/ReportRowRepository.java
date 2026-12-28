package com.analyticalrx.dataplatform.reportupload.repository;

import com.analyticalrx.dataplatform.reportupload.UploadReceipt;
import com.analyticalrx.dataplatform.reportupload.model.ReportDefinition;

import java.util.List;

public interface ReportRowRepository {

    List<String> findReportColumns(
            String schema,
            ReportDefinition definition);

    int insertRows(
            String schema,
            ReportDefinition definition,
            UploadReceipt receipt,
            List<String> databaseColumns,
            List<List<String>> orderedRows);
}