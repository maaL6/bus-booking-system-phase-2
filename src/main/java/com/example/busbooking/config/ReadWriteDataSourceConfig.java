package com.example.busbooking.config;

import com.zaxxer.hikari.HikariDataSource;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.jdbc.autoconfigure.DataSourceProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.datasource.LazyConnectionDataSourceProxy;
import org.springframework.jdbc.datasource.lookup.AbstractRoutingDataSource;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import javax.sql.DataSource;
import java.util.Map;

/**
 * Optional read/write DataSource split activated when {@code app.datasource.read.url}
 * ({@code DB_READ_URL}) is non-blank.
 *
 * <p>Transactions marked {@code @Transactional(readOnly = true)} route to {@code readDataSource}
 * (typically a streaming standby via {@code targetServerType=preferSecondary}); all other work routes
 * to {@code writeDataSource} (the primary). Wrapping in {@link LazyConnectionDataSourceProxy} defers
 * connection acquisition until the first SQL statement so Spring's transaction synchronization is
 * already active when the lookup key is evaluated.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnExpression("!'${app.datasource.read.url:}'.isBlank()")
public class ReadWriteDataSourceConfig {

    enum Target {
        WRITE,
        READ
    }

    @Bean
    @ConfigurationProperties("spring.datasource.hikari")
    public HikariDataSource writeDataSource(DataSourceProperties properties) {
        HikariDataSource ds = properties.initializeDataSourceBuilder()
                .type(HikariDataSource.class)
                .build();
        ds.setPoolName("hikari-write");
        return ds;
    }

    @Bean
    @ConfigurationProperties("spring.datasource.hikari")
    public HikariDataSource readDataSource(
            DataSourceProperties properties,
            @Value("${app.datasource.read.url}") String readUrl) {
        HikariDataSource ds = properties.initializeDataSourceBuilder()
                .type(HikariDataSource.class)
                .url(readUrl)
                .build();
        ds.setReadOnly(true);
        ds.setPoolName("hikari-read");
        return ds;
    }

    @Bean
    @Primary
    public DataSource dataSource(
            @Qualifier("writeDataSource") DataSource writeDataSource,
            @Qualifier("readDataSource") DataSource readDataSource) {
        ReadWriteRoutingDataSource routing = new ReadWriteRoutingDataSource();
        routing.setTargetDataSources(Map.of(Target.WRITE, writeDataSource, Target.READ, readDataSource));
        routing.setDefaultTargetDataSource(writeDataSource);
        routing.afterPropertiesSet();
        return new LazyConnectionDataSourceProxy(routing);
    }

    static final class ReadWriteRoutingDataSource extends AbstractRoutingDataSource {
        @Override
        protected Object determineCurrentLookupKey() {
            return TransactionSynchronizationManager.isCurrentTransactionReadOnly()
                    ? Target.READ
                    : Target.WRITE;
        }
    }
}
