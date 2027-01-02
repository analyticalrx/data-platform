package com.analyticalrx.dataplatform.webhook;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.transaction.support.TransactionTemplate;
import software.amazon.awssdk.services.sqs.SqsClient;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "app.webhook-consumer", name = "enabled", havingValue = "true")
@EnableScheduling
class ProcessedWebhookConfiguration {

    @Bean(defaultCandidate = false)
    SqsClient processedWebhookSqsClient() {
        return SqsClient.create();
    }

    @Bean(defaultCandidate = false)
    ThreadPoolTaskScheduler processedWebhookTaskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setThreadNamePrefix("webhook-consumer-");
        return scheduler;
    }

    @Bean
    ProcessedWebhookScheduler processedWebhookScheduler(
            @Qualifier("processedWebhookSqsClient") SqsClient sqs,
            @Value("${app.webhook-consumer.queue-url}") String queueUrl,
            @Value("${app.webhook-consumer.max-messages:10}") int maxMessages,
            @Value("${app.webhook-consumer.wait-time-seconds:10}") int waitTimeSeconds,
            @Qualifier("ingestionTransactionTemplate") TransactionTemplate transaction,
            ProcessedWebhookMessageProcessor processor
    ) {
        if (queueUrl == null || queueUrl.isBlank()) {
            throw new IllegalArgumentException("Configure app.webhook-consumer.queue-url when webhook consumer is enabled");
        }
        return new ProcessedWebhookScheduler(sqs, queueUrl, maxMessages, waitTimeSeconds, transaction, processor);
    }
}
