package com.analyticalrx.dataplatform.reconciliation;

import com.analyticalrx.dataplatform.auth.model.PlatformUserDetails;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.NoSuchElementException;

import static org.springframework.http.HttpStatus.NOT_FOUND;

@RestController
public class RefillReconciliationController {

    private final RefillReconciliationService reconciliationService;

    public RefillReconciliationController(RefillReconciliationService reconciliationService) {
        this.reconciliationService = reconciliationService;
    }

    @GetMapping("/api/v1/pharmacies/{pharmacyKey}/refills-due/reconciliation")
    public ResponseEntity<RefillReconciliationView> getPharmacyReconciliation(
            @AuthenticationPrincipal PlatformUserDetails user,
            @PathVariable String pharmacyKey
    ) {
        try {
            RefillReconciliationView view = reconciliationService.findPharmacyReconciliation(
                    user, pharmacyKey, Instant.now());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .body(view);
        } catch (NoSuchElementException missing) {
            throw new ResponseStatusException(NOT_FOUND);
        }
    }
}
