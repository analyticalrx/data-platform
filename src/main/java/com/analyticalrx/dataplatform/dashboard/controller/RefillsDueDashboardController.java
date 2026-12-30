package com.analyticalrx.dataplatform.dashboard.controller;

import com.analyticalrx.dataplatform.auth.model.PlatformUserDetails;
import com.analyticalrx.dataplatform.dashboard.model.RefillsDueSnapshot;
import com.analyticalrx.dataplatform.dashboard.repository.RefillsDueDashboardRepository;
import com.analyticalrx.dataplatform.pharmacy.model.PharmacyResponse;
import com.analyticalrx.dataplatform.pharmacy.repository.PharmacyRepository;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;
import java.util.Set;

@RestController
public class RefillsDueDashboardController {
    private static final Set<String> DASHBOARD_PERMISSIONS = Set.of(
            "dashboard.owner.read", "dashboard.store_manager.read", "dashboard.pharmacist.read", "dashboard.technician.read");

    private final PharmacyRepository pharmacies;
    private final RefillsDueDashboardRepository refillsDue;

    public RefillsDueDashboardController(PharmacyRepository pharmacies, RefillsDueDashboardRepository refillsDue) {
        this.pharmacies = pharmacies;
        this.refillsDue = refillsDue;
    }

    @GetMapping("/api/v1/dashboards/refills-due")
    public ResponseEntity<List<RefillsDueSnapshot>> snapshots(@AuthenticationPrincipal PlatformUserDetails user) {
        if (user == null || user.permissions().stream().noneMatch(DASHBOARD_PERMISSIONS::contains)) {
            throw new AccessDeniedException("Refills Due dashboard access denied");
        }

        Instant openedAt = Instant.now();
        List<String> pharmacyKeys = pharmacies.findAccessible(user).stream().map(PharmacyResponse::pharmacyKey).toList();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(refillsDue.findSnapshots(user, pharmacyKeys, openedAt));
    }
}
