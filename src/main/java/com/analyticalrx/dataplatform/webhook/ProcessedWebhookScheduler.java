package com.analyticalrx.dataplatform.webhook;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.support.TransactionTemplate;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.DeleteMessageRequest;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.ReceiveMessageRequest;
import software.amazon.awssdk.services.sqs.model.ReceiveMessageResponse;

import java.util.List;

/**
 * Scheduled SQS consumer that polls the processed-webhooks queue published by the Processor Lambda,
 * runs V2 transactional identity resolution and canonical persistence inside data-platform,
 * and deletes each SQS message only after the database transaction commits.
 */
final class ProcessedWebhookScheduler {

    private static final Logger log = LoggerFactory.getLogger(ProcessedWebhookScheduler.class);

    private final SqsClient sqs;
    private final String queueUrl;
    private final int maxMessages;
    private final int waitTimeSeconds;
    private final TransactionTemplate transaction;
    private final ProcessedWebhookMessageProcessor processor;

    ProcessedWebhookScheduler(
            SqsClient sqs,
            String queueUrl,
            int maxMessages,
            int waitTimeSeconds,
            TransactionTemplate transaction,
            ProcessedWebhookMessageProcessor processor
    ) {
        this.sqs = sqs;
        this.queueUrl = queueUrl;
        this.maxMessages = Math.max(1, Math.min(maxMessages, 10));
        this.waitTimeSeconds = Math.max(0, Math.min(waitTimeSeconds, 20));
        this.transaction = transaction;
        this.processor = processor;
    }

    /**
     * Polls up to {@code maxMessages} processed webhook messages from SQS and processes each
     * message in its own isolated database transaction so one bad message never blocks the batch.
     */
    @Scheduled(fixedDelayString = "${app.webhook-consumer.poll-delay:5s}", scheduler = "processedWebhookTaskScheduler")
    void poll() {
        List<Message> messages;
        try {
            ReceiveMessageResponse response = sqs.receiveMessage(ReceiveMessageRequest.builder()
                    .queueUrl(queueUrl)
                    .maxNumberOfMessages(maxMessages)
                    .waitTimeSeconds(waitTimeSeconds)
                    .build());
            messages = response.messages();
        } catch (RuntimeException failure) {
            log.warn("Could not poll processed webhook queue ({}: {})",
                    failure.getClass().getSimpleName(), failure.getMessage());
            return;
        }

        if (messages == null || messages.isEmpty()) {
            return;
        }

        for (Message message : messages) {
            processSingleMessage(message);
        }
    }

    /**
     * Runs one SQS message through {@link ProcessedWebhookMessageProcessor} inside a transaction
     * and deletes the message from SQS ONLY after the database commit succeeds. If processing fails,
     * the message stays on the queue for SQS retry / DLQ handling without logging raw payload content.
     */
    private void processSingleMessage(Message message) {
        String sqsMessageId = message.messageId();
        boolean committed;

        try {
            transaction.executeWithoutResult(status ->
                    processor.processSqsMessage(sqsMessageId, message.body()));
            committed = true;
        } catch (RuntimeException failure) {
            // Never log message.body() or failure.getMessage() because they may carry source data.
            log.warn("Processed webhook message {} failed and will retry via SQS ({})",
                    sqsMessageId, failure.getClass().getSimpleName());
            committed = false;
        }

        if (committed) {
            try {
                sqs.deleteMessage(DeleteMessageRequest.builder()
                        .queueUrl(queueUrl)
                        .receiptHandle(message.receiptHandle())
                        .build());
            } catch (RuntimeException failure) {
                // DB writes are idempotent, so a redelivered message will safely no-op.
                log.warn("Could not delete processed webhook message {} after commit ({})",
                        sqsMessageId, failure.getClass().getSimpleName());
            }
        }
    }
}
