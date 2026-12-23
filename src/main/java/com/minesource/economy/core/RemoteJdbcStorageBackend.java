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


    private void verifyServerCapabilities(java.sql.DatabaseMetaData metadata) throws SQLException {
        String product = metadata.getDatabaseProductName();
        String version = metadata.getDatabaseProductVersion();
        String expected = switch (dialect()) {
            case MYSQL -> "mysql";
            case MARIADB -> "mariadb";
            case POSTGRESQL -> "postgresql";
            case SQLITE -> throw new SQLException("Remote JDBC backend cannot use the SQLite dialect.");
        };
        if (product == null || !product.toLowerCase(java.util.Locale.ROOT).contains(expected)) {
            throw new SQLException(id() + " JDBC driver connected to an unexpected database product: " + product);
        }

        int major = metadata.getDatabaseMajorVersion();
        int minor = metadata.getDatabaseMinorVersion();
        int minimumMajor = switch (dialect()) {
            case MYSQL -> 8;
            case MARIADB -> 10;
            case POSTGRESQL -> 12;
            case SQLITE -> Integer.MAX_VALUE;
        };
        int minimumMinor = switch (dialect()) {
            case MYSQL, POSTGRESQL -> 0;
            case MARIADB -> 2;
            case SQLITE -> Integer.MAX_VALUE;
        };
        if (major < minimumMajor || major == minimumMajor && minor < minimumMinor) {
            throw new SQLException(id() + " server version " + version
                    + " is below the minimum supported version " + minimumMajor + "." + minimumMinor + ".");
        }
        if (dialect() == SqlDialect.MYSQL || dialect() == SqlDialect.MARIADB) {
            int patch = firstPatchVersion(version, major, minor);
            boolean checkEnforcementVersion = major == 8 && minor == 0 && patch >= 0 && patch < 16
                    || dialect() == SqlDialect.MARIADB && major == 10 && minor == 2 && patch >= 0 && patch < 1;
            boolean ambiguousPatch = patch < 0
                    && (major == 8 && minor == 0 || dialect() == SqlDialect.MARIADB && major == 10 && minor == 2);
            if (checkEnforcementVersion || ambiguousPatch) {
                throw new SQLException(id() + " server version " + version
                        + " cannot be confirmed to enforce CHECK constraints required by the economy schema.");
            }
        }
        if (!metadata.supportsIntegrityEnhancementFacility()) {
            throw new SQLException(id() + " JDBC metadata does not confirm support for SQL integrity constraints.");
        }
        if (!metadata.supportsTransactions() || !metadata.supportsSavepoints()
                || !metadata.supportsTransactionIsolationLevel(Connection.TRANSACTION_READ_COMMITTED)) {
            throw new SQLException(id() + " does not expose the required transaction, savepoint and READ_COMMITTED capabilities.");
        }
        if (!metadata.supportsAlterTableWithAddColumn()) {
            throw new SQLException(id() + " does not support ALTER TABLE ADD COLUMN required by schema migrations.");
        }
    }

    private static int firstPatchVersion(String version, int major, int minor) {
        if (version == null) return -1;
        java.util.regex.Matcher matcher = java.util.regex.Pattern.compile(
                "(?:^|[^0-9])" + major + "\\." + minor + "\\.(\\d+)(?:[^0-9]|$)")
                .matcher(version);
        return matcher.find() ? Integer.parseInt(matcher.group(1)) : -1;
    }

    @Override public void initialize(Connection connection, String ignored) throws SQLException {
        java.sql.DatabaseMetaData metadata = connection.getMetaData();
        verifyServerCapabilities(metadata);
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
