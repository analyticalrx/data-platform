package com.analyticalrx.dataplatform.reconciliation;

import com.analyticalrx.dataplatform.identity.IdentityReviewReason;
import com.analyticalrx.dataplatform.reconciliation.PrimeRxCanonicalWebhookWriter.CanonicalWriteResult;
import com.analyticalrx.dataplatform.reconciliation.PrimeRxRestrictedWebhookProcessor.RestrictedWebhookOutcome;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Coordinates the restricted webhook identity/minimization boundary and canonical event write
 * in a single transactional slice.
 */
@Service
public class PrimeRxWebhookIngestionService {

    public sealed interface WebhookIngestionOutcome
            permits WebhookIngestionOutcome.Ingested, WebhookIngestionOutcome.Quarantined {

        record Ingested(
                MinimizedWebhookEnvelope minimizedEnvelope,
                String serializedMinimizedJson,
                CanonicalWriteResult canonicalResult,
                Long reviewId
        ) implements WebhookIngestionOutcome {
        }

        record Quarantined(
                long tenantId,
                long rawPayloadArchiveId,
                long reviewId,
                IdentityReviewReason reason
        ) implements WebhookIngestionOutcome {
        }
    }

    private final PrimeRxRestrictedWebhookProcessor restrictedProcessor;
    private final PrimeRxCanonicalWebhookWriter canonicalWriter;

    public PrimeRxWebhookIngestionService(
            PrimeRxRestrictedWebhookProcessor restrictedProcessor,
            PrimeRxCanonicalWebhookWriter canonicalWriter
    ) {
        this.restrictedProcessor = restrictedProcessor;
        this.canonicalWriter = canonicalWriter;
    }

    @Transactional(propagation = Propagation.REQUIRED)
    public WebhookIngestionOutcome ingestWebhook(
            String trustedIntegrationKey,
            String messageId,
            String rawWebhookOrEnvelopeJson
    ) {
        RestrictedWebhookOutcome restricted = restrictedProcessor.processRestrictedWebhook(
                trustedIntegrationKey, messageId, rawWebhookOrEnvelopeJson);

        return switch (restricted) {
            case RestrictedWebhookOutcome.QuarantinedForReview quarantined -> new WebhookIngestionOutcome.Quarantined(
                    quarantined.tenantId(),
                    quarantined.rawPayloadArchiveId(),
                    quarantined.reviewId(),
                    quarantined.reason()
            );
            case RestrictedWebhookOutcome.ReadyForCanonicalWrite ready -> {
                CanonicalWriteResult writeResult = canonicalWriter.writeCanonicalEvent(ready.envelope());
                yield new WebhookIngestionOutcome.Ingested(
                        ready.envelope(),
                        ready.serializedMinimizedJson(),
                        writeResult,
                        ready.reviewId()
                );
            }
        };
    }
}
