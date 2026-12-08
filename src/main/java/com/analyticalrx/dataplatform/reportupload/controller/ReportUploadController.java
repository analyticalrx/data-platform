
package com.analyticalrx.dataplatform.reportupload.controller;

import java.util.List;

import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import com.analyticalrx.dataplatform.auth.model.PlatformUserDetails;
import com.analyticalrx.dataplatform.reportupload.dto.ReportUploadHistoryItem;
import com.analyticalrx.dataplatform.reportupload.dto.ReportUploadResponse;
import com.analyticalrx.dataplatform.reportupload.dto.ReportUploadStatusResponse;
import com.analyticalrx.dataplatform.reportupload.service.ReportUploadService;

@RestController
@RequestMapping("/api/v1/report-uploads")
public class ReportUploadController {

    private final ReportUploadService reportUploadService;

    public ReportUploadController(
            ReportUploadService reportUploadService) {
        this.reportUploadService = reportUploadService;
    }

    // POST /api/v1/report-uploads
    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<ReportUploadResponse> uploadReport(
            @AuthenticationPrincipal PlatformUserDetails user,
            @RequestParam String pharmacyKey,
            @RequestParam String reportType,
            @RequestPart("file") MultipartFile file) {

        ReportUploadResponse response =
                reportUploadService.uploadReport(
                        user, pharmacyKey, reportType, file);

        return ResponseEntity
                .accepted()
                .body(response);
    }

    @GetMapping
    public List<ReportUploadHistoryItem> listRecentUploads(
            @AuthenticationPrincipal PlatformUserDetails user) {
        return reportUploadService.listRecentUploads(user);
    }

    // GET /api/v1/report-uploads/{uploadId}
    @GetMapping("/{uploadId}")
    public ReportUploadStatusResponse getUploadStatus(
            @AuthenticationPrincipal PlatformUserDetails user,
           @PathVariable long uploadId) {

        return reportUploadService.getUploadStatus(user, uploadId);
    }
}
