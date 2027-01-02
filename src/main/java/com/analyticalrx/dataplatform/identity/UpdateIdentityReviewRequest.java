package com.analyticalrx.dataplatform.identity;

import jakarta.validation.constraints.NotBlank;

public record UpdateIdentityReviewRequest(
        @NotBlank String status
) {
}
