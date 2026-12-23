package com.minesource.economy.core;

import java.io.File;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;

/** Shared connection and durability contract for remote JDBC providers. */
abstract class RemoteJdbcStorageBackend implements StorageBackend {
    private final Driver driver;
    private final String url;
    private final Properties properties;

    RemoteJdbcStorageBackend(ClassLoader loader, String driverClass, String url,
                              String username, String password, boolean tls) throws Exception {
        if (url == null || !url.startsWith("jdbc:") || url.length() > 2048)
            throw new IllegalArgumentException("Invalid JDBC endpoint");
        this.driver = (Driver) Class.forName(driverClass, true, loader).getDeclaredConstructor().newInstance();
        this.url = url;
        this.properties = new Properties();
        if (username != null && !username.isBlank()) properties.setProperty("user", username);
        if (password != null && !password.isEmpty()) properties.setProperty("password", password);
        configureTls(properties, tls);
    }

    abstract void configureTls(Properties properties, boolean tls);

    @Override public Driver driver() { return driver; }
    @Override public String jdbcUrl(File ignored) { return url; }

    @Override public Connection connect(String ignored) throws SQLException {
        Connection connection = driver.connect(url, properties);
        if (connection == null) throw new SQLException(id() + " rejected the configured JDBC URL");
        try {
            configure(connection, false);
            return connection;
        } catch (SQLException failure) {
            try { connection.close(); } catch (SQLException closeFailure) {
                failure.addSuppressed(closeFailure);
            }
            throw failure;
        }
    }

    @Override public void initialize(Connection connection, String ignored) throws SQLException {
        java.sql.DatabaseMetaData metadata = connection.getMetaData();
        if (!metadata.supportsTransactions()) {
            throw new SQLException(id() + " must support JDBC transactions for economic writes.");
        }
        if (!metadata.supportsSavepoints()) {
            throw new SQLException(id() + " must support JDBC savepoints for safe nested operations.");
        }
        if (!metadata.supportsTransactionIsolationLevel(Connection.TRANSACTION_READ_COMMITTED)) {
            throw new SQLException(id() + " does not support the required READ_COMMITTED isolation level.");
        }
        connection.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        if (connection.getTransactionIsolation() != Connection.TRANSACTION_READ_COMMITTED) {
            throw new SQLException(id() + " did not apply READ_COMMITTED transaction isolation.");
        }
        connection.setAutoCommit(true);
    }

    @Override public void configure(Connection connection, boolean readOnly) throws SQLException {
        connection.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        connection.setReadOnly(readOnly);
    }

    @Override public void backup(Connection connection, File destination) throws SQLException {
        throw new SQLException(id() + " does not support SQLite-style file snapshots; use database-native backups.");
    }

    @Override public void checkpoint(Connection connection) throws SQLException {
        // Remote engines own their checkpoint and WAL lifecycle.
    }

    @Override public void verifyFileBackup(File candidate, int maximumSchemaVersion) throws SQLException {
        throw new SQLException(id() + " backups must be verified using the database vendor's backup tooling.");
    }

    @Override public boolean supportsFileBackup() { return false; }
    @Override public boolean supportsSharedTransactions() { return true; }
}
