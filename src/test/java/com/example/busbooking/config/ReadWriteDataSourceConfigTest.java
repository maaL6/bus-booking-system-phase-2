package com.example.busbooking.config;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.lookup.AbstractRoutingDataSource;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ReadWriteDataSourceConfigTest {

    @AfterEach
    void clearTxSync() {
        TransactionSynchronizationManager.setCurrentTransactionReadOnly(false);
    }

    @Test
    void routesReadOnlyTransactionsToReadPoolAndWritesToWritePool() throws SQLException {
        DataSource writeDs = mock(DataSource.class);
        DataSource readDs = mock(DataSource.class);
        Connection writeConn = mock(Connection.class);
        Connection readConn = mock(Connection.class);
        when(writeDs.getConnection()).thenReturn(writeConn);
        when(readDs.getConnection()).thenReturn(readConn);

        ReadWriteDataSourceConfig.ReadWriteRoutingDataSource routing =
                new ReadWriteDataSourceConfig.ReadWriteRoutingDataSource();
        routing.setTargetDataSources(Map.of(
                ReadWriteDataSourceConfig.Target.WRITE, writeDs,
                ReadWriteDataSourceConfig.Target.READ, readDs));
        routing.setDefaultTargetDataSource(writeDs);
        routing.afterPropertiesSet();

        assertThat(routing.determineCurrentLookupKey()).isEqualTo(ReadWriteDataSourceConfig.Target.WRITE);
        assertThat(routing.getConnection()).isSameAs(writeConn);
        verify(writeDs).getConnection();
        verifyNoInteractions(readDs);

        TransactionSynchronizationManager.setCurrentTransactionReadOnly(true);
        assertThat(routing.determineCurrentLookupKey()).isEqualTo(ReadWriteDataSourceConfig.Target.READ);
        assertThat(routing.getConnection()).isSameAs(readConn);
        verify(readDs).getConnection();
    }
}
