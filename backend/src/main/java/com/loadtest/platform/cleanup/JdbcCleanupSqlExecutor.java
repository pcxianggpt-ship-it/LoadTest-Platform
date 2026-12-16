package com.loadtest.platform.cleanup;

import com.loadtest.platform.projectconfig.BusinessDatabaseService;
import java.sql.Connection;
import java.sql.Statement;
import org.springframework.stereotype.Component;

@Component
public class JdbcCleanupSqlExecutor implements CleanupSqlExecutor {

    @Override
    public int execute(BusinessDatabase database, String sql) {
        try (Connection connection = BusinessDatabaseService.open(database);
                Statement statement = connection.createStatement()) {
            return statement.executeUpdate(sql);
        } catch (Exception exception) {
            throw new IllegalStateException(exception.getMessage(), exception);
        }
    }
}
