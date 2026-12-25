package com.yadony.api.supervision;

import com.yadony.api.common.supervision.ObservedService;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DatabaseProbeTest {

    @Test
    void checksTheConnectionAndReturnsIt() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.isValid(anyInt())).thenReturn(true, false);
        DatabaseProbe probe = new DatabaseProbe(dataSource);

        assertThatCode(probe::check).doesNotThrowAnyException();
        assertThatThrownBy(probe::check).isInstanceOf(SQLException.class);
        verify(connection, times(2)).close();
        assertThat(probe.service()).isEqualTo(ObservedService.DATABASE);
    }
}
