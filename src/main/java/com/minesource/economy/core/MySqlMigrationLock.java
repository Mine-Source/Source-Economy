package com.minesource.economy.core;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

/**
 * Session-scoped schema migration lock shared by MySQL and MariaDB.
 *
 * <p>The lock deliberately lives on the same physical JDBC connection used for
 * DDL. It is not a transaction lock: MySQL-family DDL may commit implicitly.
 * Closing this object releases the lock, while losing the JDBC session releases
 * it server-side.</p>
 *
 * <p>The startup migration runner acquires this lock before inspecting or
 * modifying the shared schema and retains it through journal updates.</p>
 */
final class MySqlMigrationLock implements AutoCloseable {
    private static final String LOCK_NAME = "source_economy:schema_migration";
    private final Connection connection;
    private boolean closed;

    private MySqlMigrationLock(Connection connection) {
        this.connection = connection;
    }

    static MySqlMigrationLock acquire(Connection connection, int timeoutSeconds) throws SQLException {
        if (connection == null || connection.isClosed()) {
            throw new SQLException("A live JDBC connection is required for the migration lock.");
        }
        if (timeoutSeconds < 0 || timeoutSeconds > 300) {
            throw new IllegalArgumentException("Migration lock timeout must be between 0 and 300 seconds.");
        }
        try (PreparedStatement statement = connection.prepareStatement("SELECT GET_LOCK(?, ?)")) {
            statement.setString(1, LOCK_NAME);
            statement.setInt(2, timeoutSeconds);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) {
                    throw new SQLException("MySQL/MariaDB did not return a migration lock result.");
                }
                int acquired = result.getInt(1);
                boolean unknown = result.wasNull();
                if (unknown || acquired != 1) {
                    throw new SQLException(!unknown && acquired == 0
                            ? "Another Source Economy node is already migrating this MySQL/MariaDB schema."
                            : "MySQL/MariaDB could not determine migration lock ownership.");
                }
            }
        }
        return new MySqlMigrationLock(connection);
    }

    @Override
    public void close() throws SQLException {
        if (closed) return;
        if (connection.isClosed()) {
            // The server releases session-scoped locks when the physical session ends.
            closed = true;
            return;
        }
        try (PreparedStatement statement = connection.prepareStatement("SELECT RELEASE_LOCK(?)")) {
            statement.setString(1, LOCK_NAME);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) {
                    throw new SQLException("MySQL/MariaDB did not return a migration lock release result.");
                }
                int released = result.getInt(1);
                if (result.wasNull() || released != 1) {
                    throw new SQLException("MySQL/MariaDB migration lock was not owned at release time.");
                }
            }
        }
        closed = true;
    }
}
