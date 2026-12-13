package com.example.busbooking.config;

import com.example.busbooking.business.consistency.StandbyReadAllowed;
import com.zaxxer.hikari.HikariDataSource;
import org.aopalliance.intercept.MethodInterceptor;
import org.springframework.aop.Advisor;
import org.springframework.aop.support.DefaultPointcutAdvisor;
import org.springframework.aop.support.annotation.AnnotationMatchingPointcut;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.jdbc.autoconfigure.DataSourceProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.core.Ordered;
import org.springframework.jdbc.datasource.LazyConnectionDataSourceProxy;
import org.springframework.jdbc.datasource.lookup.AbstractRoutingDataSource;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import javax.sql.DataSource;
import java.util.Map;

/**
 * Optional read/write DataSource split activated when {@code app.datasource.read.url}
 * ({@code DB_READ_URL}) is non-blank.
 *
 * <p>A transaction routes to {@code readDataSource} (typically an asynchronous streaming standby via
 * {@code targetServerType=preferSecondary}) only when it is {@code @Transactional(readOnly = true)}
 * <em>and</em> was started inside a method marked {@link StandbyReadAllowed}. All other work, including
 * read-only transactions without the marker, routes to {@code writeDataSource} (the primary): the standby
 * lags the primary, and reading a booking, an account or an admin row there right after writing it
 * would miss the write.
 *
 * <p>Wrapping in {@link LazyConnectionDataSourceProxy} defers connection acquisition until the first SQL
 * statement, so the transaction's read-only flag and the marker are both in place when the lookup key
 * is evaluated. The marker advisor runs outside the transaction interceptor for the same reason.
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

    /** Opens a {@link StandbyReadScope} around every {@link StandbyReadAllowed} method. */
    @Bean
    public Advisor standbyReadAdvisor() {
        return standbyReadAdvisorInstance();
    }

    static Advisor standbyReadAdvisorInstance() {
        MethodInterceptor interceptor = invocation -> {
            StandbyReadScope.enter();
            try {
                return invocation.proceed();
            } finally {
                StandbyReadScope.exit();
            }
        };
        var advisor = new DefaultPointcutAdvisor(
                AnnotationMatchingPointcut.forMethodAnnotation(StandbyReadAllowed.class), interceptor);
        advisor.setOrder(Ordered.HIGHEST_PRECEDENCE);
        return advisor;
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
            return TransactionSynchronizationManager.isCurrentTransactionReadOnly() && StandbyReadScope.isActive()
                    ? Target.READ
                    : Target.WRITE;
        }
    }

    /** Per-thread nesting depth of {@link StandbyReadAllowed} calls. */
    static final class StandbyReadScope {
        private static final ThreadLocal<Integer> DEPTH = new ThreadLocal<>();

        private StandbyReadScope() {
        }

        static void enter() {
            Integer depth = DEPTH.get();
            DEPTH.set(depth == null ? 1 : depth + 1);
        }

        static void exit() {
            Integer depth = DEPTH.get();
            if (depth == null || depth <= 1) {
                DEPTH.remove();
            } else {
                DEPTH.set(depth - 1);
            }
        }

        static boolean isActive() {
            return DEPTH.get() != null;
        }
    }
}
