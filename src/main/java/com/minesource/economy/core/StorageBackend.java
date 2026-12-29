package com.minesource.economy.core;

import java.io.File;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.SQLException;

/**
 * Connection and durability boundary for the persistence layer.
 *
 * Implementations return independent JDBC connections and configure every
 * connection before exposing it to application code. SQLite is the default
 * local provider; MySQL and MariaDB are opt-in shared providers with explicit
 * migration, transaction, integrity and schema-verification contracts.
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
    /** Read-only capability checks that must pass before any migration DDL is issued. */
    default void verifyMigrationCapabilities(Connection connection) throws SQLException {
        // Local providers have no remote server capabilities to preflight.
    }

    default void verifySchema(Connection connection) throws SQLException {
        // Providers without additional catalog checks may rely on their migration contract.
    }

    /** Release provider-owned classloaders and resources after every connection has closed. */
    default void close() throws Exception {}

    boolean supportsFileBackup();
    boolean supportsSharedTransactions();
}
