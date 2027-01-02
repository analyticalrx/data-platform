package com.analyticalrx.dataplatform.config;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;

/**
 * Provides a dedicated ingestion JdbcTemplate and TransactionTemplate backed by the
 * arx_ingestion_rw database role when app.ingestion-datasource.* is configured, keeping
 * the primary API DataSource isolated on arx_api_rw (zero access to restricted.*).
 * Falls back cleanly to the primary DataSource when ingestion credentials are omitted.
 */
@Configuration(proxyBeanMethods = false)
public class IngestionDataSourceConfiguration {

    /**
     * Creates a dedicated HikariCP DataSource for background ingestion workers (arx_ingestion_rw)
     * when app.ingestion-datasource.* is set; otherwise falls back to the primary DataSource
     * so local dev and tests work without configuring two database accounts.
     */
    @Bean(name = "ingestionDataSource", defaultCandidate = false)
    public DataSource ingestionDataSource(
            DataSource primaryDataSource,
            @Value("${app.ingestion-datasource.url:}") String url,
            @Value("${app.ingestion-datasource.username:}") String username,
            @Value("${app.ingestion-datasource.password:}") String password,
            @Value("${app.ingestion-datasource.max-pool-size:5}") int maxPoolSize
    ) {
        if (username == null || username.isBlank() || url == null || url.isBlank()) {
            return primaryDataSource;
        }
        HikariConfig config = new HikariConfig();
        config.setPoolName("ingestion-hikari");
        config.setJdbcUrl(url.strip());
        config.setUsername(username.strip());
        config.setPassword(password == null ? "" : password);
        config.setMaximumPoolSize(Math.max(1, maxPoolSize));
        return new HikariDataSource(config);
    }

    /** JdbcTemplate bound to the ingestion DataSource (access to app.* and restricted.* under RLS). */
    @Bean(name = "ingestionJdbcTemplate", defaultCandidate = false)
    public JdbcTemplate ingestionJdbcTemplate(
            @Qualifier("ingestionDataSource") DataSource ingestionDataSource
    ) {
        return new JdbcTemplate(ingestionDataSource);
    }

    /** TransactionTemplate paired with ingestionDataSource so RLS set_config stays local to each job. */
    @Bean(name = "ingestionTransactionTemplate", defaultCandidate = false)
    public TransactionTemplate ingestionTransactionTemplate(
            DataSource primaryDataSource,
            PlatformTransactionManager primaryTxManager,
            @Qualifier("ingestionDataSource") DataSource ingestionDataSource
    ) {
        if (ingestionDataSource == primaryDataSource) {
            return new TransactionTemplate(primaryTxManager);
        }
        return new TransactionTemplate(new DataSourceTransactionManager(ingestionDataSource));
    }
}
