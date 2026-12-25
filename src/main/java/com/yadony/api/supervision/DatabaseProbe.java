package com.yadony.api.supervision;

import com.yadony.api.common.supervision.ObservedService;
import com.yadony.api.common.supervision.ServiceProbe;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;

@Component
class DatabaseProbe implements ServiceProbe {

    private static final int TIMEOUT_SECONDS = 5;

    private final DataSource dataSource;

    DatabaseProbe(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    @Override
    public ObservedService service() {
        return ObservedService.DATABASE;
    }

    @Override
    public void check() throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            if (!connection.isValid(TIMEOUT_SECONDS)) {
                throw new SQLException("connection not valid");
            }
        }
    }
}
