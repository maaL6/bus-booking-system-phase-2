package com.example.busbooking.config;

import com.example.busbooking.business.consistency.StandbyReadAllowed;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ReadWriteDataSourceConfigTest {

    @AfterEach
    void clearTxSync() {
        TransactionSynchronizationManager.setCurrentTransactionReadOnly(false);
        while (ReadWriteDataSourceConfig.StandbyReadScope.isActive()) {
            ReadWriteDataSourceConfig.StandbyReadScope.exit();
        }
    }

    @Test
    void readOnlyTransactionWithoutTheMarkerReadsThePrimary() throws SQLException {
        DataSource writeDs = mock(DataSource.class);
        DataSource readDs = mock(DataSource.class);
        Connection writeConn = mock(Connection.class);
        when(writeDs.getConnection()).thenReturn(writeConn);
        var routing = routing(writeDs, readDs);

        assertThat(routing.determineCurrentLookupKey()).isEqualTo(ReadWriteDataSourceConfig.Target.WRITE);

        TransactionSynchronizationManager.setCurrentTransactionReadOnly(true);
        assertThat(routing.determineCurrentLookupKey()).isEqualTo(ReadWriteDataSourceConfig.Target.WRITE);
        assertThat(routing.getConnection()).isSameAs(writeConn);
        verify(writeDs).getConnection();
        verifyNoInteractions(readDs);
    }

    @Test
    void onlyAMarkedReadOnlyTransactionReadsTheStandby() throws SQLException {
        DataSource writeDs = mock(DataSource.class);
        DataSource readDs = mock(DataSource.class);
        Connection readConn = mock(Connection.class);
        when(readDs.getConnection()).thenReturn(readConn);
        var routing = routing(writeDs, readDs);

        ReadWriteDataSourceConfig.StandbyReadScope.enter();
        // A read-write transaction inside a marked method still writes to the primary.
        assertThat(routing.determineCurrentLookupKey()).isEqualTo(ReadWriteDataSourceConfig.Target.WRITE);

        TransactionSynchronizationManager.setCurrentTransactionReadOnly(true);
        assertThat(routing.determineCurrentLookupKey()).isEqualTo(ReadWriteDataSourceConfig.Target.READ);
        assertThat(routing.getConnection()).isSameAs(readConn);
        verifyNoInteractions(writeDs);
    }

    @Test
    void advisorScopesTheMarkerToTheAnnotatedCallIncludingNestingAndExceptions() {
        Probe target = new Probe();
        ProxyFactory pf = new ProxyFactory(target);
        pf.setProxyTargetClass(true);
        pf.addAdvisor(ReadWriteDataSourceConfig.standbyReadAdvisorInstance());
        Probe proxy = (Probe) pf.getProxy();
        target.self = proxy;

        assertThat(proxy.unmarked()).isFalse();
        assertThat(proxy.marked()).isTrue();
        assertThat(ReadWriteDataSourceConfig.StandbyReadScope.isActive()).isFalse();

        // Leaving the inner marked call must not clear the outer one.
        assertThat(proxy.markedCallingMarked()).isTrue();
        assertThat(ReadWriteDataSourceConfig.StandbyReadScope.isActive()).isFalse();

        assertThatThrownBy(proxy::markedThrowing).isInstanceOf(IllegalStateException.class);
        assertThat(ReadWriteDataSourceConfig.StandbyReadScope.isActive()).isFalse();
    }

    private static ReadWriteDataSourceConfig.ReadWriteRoutingDataSource routing(DataSource writeDs, DataSource readDs) {
        var routing = new ReadWriteDataSourceConfig.ReadWriteRoutingDataSource();
        routing.setTargetDataSources(Map.of(
                ReadWriteDataSourceConfig.Target.WRITE, writeDs,
                ReadWriteDataSourceConfig.Target.READ, readDs));
        routing.setDefaultTargetDataSource(writeDs);
        routing.afterPropertiesSet();
        return routing;
    }

    public static class Probe {
        Probe self;

        public boolean unmarked() {
            return ReadWriteDataSourceConfig.StandbyReadScope.isActive();
        }

        @StandbyReadAllowed
        public boolean marked() {
            return ReadWriteDataSourceConfig.StandbyReadScope.isActive();
        }

        @StandbyReadAllowed
        public boolean markedCallingMarked() {
            self.marked();
            return ReadWriteDataSourceConfig.StandbyReadScope.isActive();
        }

        @StandbyReadAllowed
        public void markedThrowing() {
            throw new IllegalStateException("boom");
        }
    }
}
