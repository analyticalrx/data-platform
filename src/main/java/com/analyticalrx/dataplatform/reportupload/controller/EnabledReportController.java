
package com.analyticalrx.dataplatform.reportupload.controller;

import java.util.List;

import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.analyticalrx.dataplatform.auth.model.PlatformUserDetails;
import com.analyticalrx.dataplatform.reportupload.service.EnabledReportService;

@RestController
@RequestMapping("/api/v1/report-uploads")
public class EnabledReportController {

    private final EnabledReportService enabledReportService;

    public EnabledReportController(
            EnabledReportService enabledReportService) {
        this.enabledReportService = enabledReportService;
    }

    @GetMapping("/enabled-reports")
    public List<String> getEnabledReports(
            @AuthenticationPrincipal PlatformUserDetails user) {

        if (user == null) {
            throw new ResponseStatusException(
                    HttpStatus.UNAUTHORIZED,
                    "Authentication required");
        }

        return enabledReportService.getEnabledReports();
    }
}
