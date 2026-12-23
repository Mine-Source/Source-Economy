package com.minesource.economy.core;

import java.io.File;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;

/** SQLite implementation: one local database file per server instance. */
final class SQLiteStorageBackend implements StorageBackend {
    private final Driver driver;

    SQLiteStorageBackend(ClassLoader loader) throws Exception {
        Class<?> type = Class.forName("org.sqlite.JDBC", true, loader);
        this.driver = (Driver) type.getDeclaredConstructor().newInstance();
    }

    @Override public String id() { return "sqlite"; }
    @Override public SqlDialect dialect() { return SqlDialect.SQLITE; }
    @Override public Driver driver() { return driver; }
    @Override public String jdbcUrl(File dataFile) { return "jdbc:sqlite:" + dataFile.getAbsolutePath(); }

    @Override
    public Connection connect(String jdbcUrl) throws SQLException {
        Connection connection = driver.connect(jdbcUrl, new Properties());
        if (connection == null) throw new SQLException("SQLite rejected the configured JDBC URL");
        return connection;
    }

    @Override
    public void initialize(Connection connection, String synchronousMode) throws SQLException {
        String mode = synchronousMode == null ? "FULL" : synchronousMode.toUpperCase(java.util.Locale.ROOT);
        if (!java.util.Set.of("FULL", "NORMAL").contains(mode)) mode = "FULL";
        try (Statement statement = connection.createStatement()) {
            statement.execute("PRAGMA journal_mode=WAL");
            statement.execute("PRAGMA synchronous=" + mode);
        }
    }

    @Override
    public void backup(Connection connection, File destination) throws SQLException {
        try (Statement setup = connection.createStatement()) {
            setup.execute("PRAGMA busy_timeout=5000");
        }
        try (Statement statement = connection.createStatement()) {
            statement.execute("VACUUM INTO '" + destination.getAbsolutePath().replace("'", "''") + "'");
        }
    }

    @Override
    public void configure(Connection connection, boolean readOnly) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("PRAGMA foreign_keys=ON");
            statement.execute("PRAGMA busy_timeout=500");
            if (readOnly) statement.execute("PRAGMA query_only=ON");
        }
    }

    @Override
    public void checkpoint(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("PRAGMA wal_checkpoint(TRUNCATE)");
        }
    }

    @Override public boolean supportsFileBackup() { return true; }
    @Override public boolean supportsSharedTransactions() { return false; }
}
