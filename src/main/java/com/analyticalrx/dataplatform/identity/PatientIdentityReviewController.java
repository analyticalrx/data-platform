package com.analyticalrx.dataplatform.identity;

import com.analyticalrx.dataplatform.auth.model.PlatformUserDetails;
import jakarta.validation.Valid;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/v1/identity-reviews")
public class PatientIdentityReviewController {

    private final PatientIdentityReviewService reviewService;

    public PatientIdentityReviewController(PatientIdentityReviewService reviewService) {
        this.reviewService = reviewService;
    }

    @GetMapping
    public ResponseEntity<List<IdentityReviewItem>> list(
            @AuthenticationPrincipal PlatformUserDetails user,
            @RequestParam(defaultValue = "OPEN") String status,
            @RequestParam(required = false) String pharmacyKey,
            @RequestParam(defaultValue = "50") int limit
    ) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(reviewService.listReviews(user, status, pharmacyKey, limit));
    }

    @PatchMapping("/{id}")
    public ResponseEntity<IdentityReviewItem> updateStatus(
            @AuthenticationPrincipal PlatformUserDetails user,
            @PathVariable long id,
            @Valid @RequestBody UpdateIdentityReviewRequest request
    ) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(reviewService.updateStatus(user, id, request.status()));
    }
}
