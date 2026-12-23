package com.minesource.economy.core;

import java.io.File;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.SQLException;

/**
 * Connection and durability boundary for the persistence layer.
 *
 * Implementations must return independent JDBC connections and configure every
 * connection before it is exposed to application code. SQLite is the only
 * production backend currently enabled; shared SQL backends must not be enabled
 * until their dialect-aware migrations and transaction semantics are complete.
 */
interface StorageBackend {
    String id();
    SqlDialect dialect();
    Driver driver();
    String jdbcUrl(File dataFile);
    Connection connect(String jdbcUrl) throws SQLException;
    void configure(Connection connection, boolean readOnly) throws SQLException;
    void initialize(Connection connection, String synchronousMode) throws SQLException;
    void backup(Connection connection, File destination) throws SQLException;
    void checkpoint(Connection connection) throws SQLException;
    void verifyFileBackup(File candidate, int maximumSchemaVersion) throws SQLException;
    /** Verifies that the created schema preserves the transactional and key constraints required by the economy. */
    default void verifySchema(Connection connection) throws SQLException {
        // SQLite validates its schema through the backup/integrity verification path.
    }

    boolean supportsFileBackup();
    boolean supportsSharedTransactions();
}
