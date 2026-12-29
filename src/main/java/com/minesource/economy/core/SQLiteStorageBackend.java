package com.minesource.economy.core;

import java.io.File;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.Enumeration;
import java.net.URL;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;

/** SQLite implementation: one local database file per server instance. */
final class SQLiteStorageBackend implements StorageBackend {
    // Keep one loader for this plugin classloader's lifetime. SQLite loads JNI libraries
    // into the JVM and cannot safely be loaded again from a fresh classloader on plugin re-enable.
    private static volatile SqliteDriverClassLoader sharedDriverClassLoader;
    private static volatile Driver sharedDriver;
    private final Driver driver;

    SQLiteStorageBackend(SourceEconomyPlugin plugin) throws Exception {
        this.driver = driverFor(plugin);
        plugin.getLogger().info("SQLite JDBC " + driver.getMajorVersion() + "." + driver.getMinorVersion()
                + " loaded from Source Economy JAR via isolated child-first classloader.");
    }

    private static synchronized Driver driverFor(SourceEconomyPlugin plugin) throws Exception {
        if (sharedDriver != null) return sharedDriver;
        URL pluginJar = SQLiteStorageBackend.class.getProtectionDomain().getCodeSource().getLocation();
        ClassLoader pluginClassLoader = plugin.getClass().getClassLoader();
        try {
            Class<?> shared = Class.forName("org.sqlite.JDBC", false, pluginClassLoader);
            URL sharedSource = shared.getProtectionDomain().getCodeSource() == null
                    ? null : shared.getProtectionDomain().getCodeSource().getLocation();
            if (sharedSource != null && !pluginJar.toURI().normalize().equals(sharedSource.toURI().normalize())) {
                plugin.getLogger().warning("Detected server-shared SQLite JDBC from " + sharedSource
                        + "; using an isolated copy from the Source Economy JAR.");
            }
        } catch (ClassNotFoundException noSharedDriver) {
            // No server-global SQLite class is visible; the isolated loader still guarantees ownership.
        }
        SqliteDriverClassLoader isolated = new SqliteDriverClassLoader(pluginJar, pluginClassLoader);
        try {
            Class<?> type = Class.forName("org.sqlite.JDBC", true, isolated);
            URL driverSource = type.getProtectionDomain().getCodeSource() == null
                    ? null : type.getProtectionDomain().getCodeSource().getLocation();
            if (driverSource == null || !pluginJar.toURI().normalize().equals(driverSource.toURI().normalize())) {
                throw new IllegalStateException("The SQLite JDBC driver was not loaded from the Source Economy plugin JAR; refusing to use a server-provided driver.");
            }
            Driver loaded = (Driver) type.getDeclaredConstructor().newInstance();
            sharedDriverClassLoader = isolated;
            sharedDriver = loaded;
            return loaded;
        } catch (Exception | Error failure) {
            try { isolated.close(); } catch (IOException closeFailure) { failure.addSuppressed(closeFailure); }
            throw failure;
        }
    }

    /**
     * SQLite JDBC uses package-bound JNI symbols and native resources. Isolate its
     * original org.sqlite namespace from other plugins without relocating it.
     */
    private static final class SqliteDriverClassLoader extends URLClassLoader {
        static {
            registerAsParallelCapable();
        }

        SqliteDriverClassLoader(URL pluginJar, ClassLoader parent) {
            super(new URL[]{pluginJar}, parent);
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (!name.startsWith("org.sqlite.")) return super.loadClass(name, resolve);
            synchronized (getClassLoadingLock(name)) {
                Class<?> loaded = findLoadedClass(name);
                if (loaded == null) {
                    try {
                        loaded = findClass(name);
                    } catch (ClassNotFoundException missingFromPluginJar) {
                        loaded = super.loadClass(name, false);
                    }
                }
                if (resolve) resolveClass(loaded);
                return loaded;
            }
        }

        @Override
        public URL getResource(String name) {
            if (name.startsWith("org/sqlite/")) {
                URL own = findResource(name);
                if (own != null) return own;
            }
            return super.getResource(name);
        }

        @Override
        public Enumeration<URL> getResources(String name) throws IOException {
            if (name.startsWith("org/sqlite/")) {
                Enumeration<URL> own = findResources(name);
                if (own.hasMoreElements()) return own;
            }
            return super.getResources(name);
        }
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


    @Override
    public void verifyFileBackup(File candidate, int maximumSchemaVersion) throws SQLException {
        try (Connection check = driver.connect("jdbc:sqlite:" + candidate.getAbsolutePath(), new Properties())) {
            if (check == null) throw new SQLException("SQLite rejected the backup file.");
            try (Statement statement = check.createStatement();
                 java.sql.ResultSet result = statement.executeQuery("PRAGMA integrity_check")) {
                if (!result.next() || !"ok".equalsIgnoreCase(result.getString(1)) || result.next()) {
                    throw new SQLException("Backup failed PRAGMA integrity_check.");
                }
            }
            int version;
            try (Statement statement = check.createStatement();
                 java.sql.ResultSet result = statement.executeQuery("SELECT value FROM meta WHERE key='schema_version'")) {
                if (!result.next()) throw new SQLException("Backup has no schema_version.");
                try {
                    version = Integer.parseInt(result.getString(1));
                } catch (NumberFormatException invalid) {
                    throw new SQLException("Backup has an invalid schema_version.", invalid);
                }
            }
            if (version < 1 || version > maximumSchemaVersion) {
                throw new SQLException("Backup schema version " + version + " is not supported by this plugin.");
            }
            try (Statement statement = check.createStatement();
                 java.sql.ResultSet result = statement.executeQuery("PRAGMA foreign_key_check")) {
                if (result.next()) throw new SQLException("Backup contains foreign-key violations.");
            }
            // Current-version backups must also contain every migration-defined table,
            // column and index. Older pre-migration snapshots remain valid restore points
            // and will be upgraded before the live schema verifier runs.
            if (version == maximumSchemaVersion) verifySchema(check);
        }
    }

    @Override
    public void verifySchema(Connection connection) throws SQLException {
        java.util.Set<String> tables = new java.util.HashSet<>();
        try (Statement statement = connection.createStatement();
             java.sql.ResultSet rs = statement.executeQuery(
                     "SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'")) {
            while (rs.next()) tables.add(rs.getString(1).toLowerCase(java.util.Locale.ROOT));
        }
        for (String expected : Migrations.expectedTableNames()) {
            if (!tables.contains(expected.toLowerCase(java.util.Locale.ROOT))) {
                throw new SQLException("SQLite is missing required Source Economy table '" + expected + "'.");
            }
        }
        java.util.Map<String, String> triggers = new java.util.HashMap<>();
        try (Statement statement = connection.createStatement();
             java.sql.ResultSet rs = statement.executeQuery(
                     "SELECT name,tbl_name FROM sqlite_master WHERE type='trigger'")) {
            while (rs.next()) triggers.put(rs.getString(1), rs.getString(2));
        }
        for (java.util.Map.Entry<String, String> expected : Migrations.expectedTriggerTables().entrySet()) {
            if (!expected.getValue().equals(triggers.get(expected.getKey()))) {
                throw new SQLException("SQLite is missing required integrity trigger '"
                        + expected.getKey() + "' on table '" + expected.getValue() + "'.");
            }
        }
        java.util.Map<String, String> indexes = new java.util.HashMap<>();
        java.util.Map<String, Boolean> uniqueIndexes = new java.util.HashMap<>();
        try (Statement statement = connection.createStatement();
             java.sql.ResultSet rs = statement.executeQuery(
                     "SELECT name,tbl_name,sql FROM sqlite_master WHERE type='index'")) {
            while (rs.next()) {
                String name = rs.getString(1).toLowerCase(java.util.Locale.ROOT);
                indexes.put(name, rs.getString(2).toLowerCase(java.util.Locale.ROOT));
                String definition = rs.getString(3);
                uniqueIndexes.put(name, definition != null
                        && definition.toUpperCase(java.util.Locale.ROOT).startsWith("CREATE UNIQUE INDEX"));
            }
        }
        java.util.Map<String, String> expectedIndexes = Migrations.expectedIndexTables();
        java.util.Set<String> expectedUnique = Migrations.expectedUniqueIndexTables().keySet();
        for (java.util.Map.Entry<String, String> expected : expectedIndexes.entrySet()) {
            boolean actualUnique = Boolean.TRUE.equals(uniqueIndexes.get(expected.getKey()));
            boolean shouldBeUnique = expectedUnique.contains(expected.getKey());
            if (!expected.getValue().equals(indexes.get(expected.getKey())) || actualUnique != shouldBeUnique) {
                throw new SQLException("SQLite has a missing or incompatible index '"
                        + expected.getKey() + "' on table '" + expected.getValue()
                        + "' (unique=" + shouldBeUnique + ").");
            }
        }
        for (java.util.Map.Entry<String, java.util.List<String>> expected : Migrations.expectedColumns().entrySet()) {
            java.util.Set<String> columns = new java.util.HashSet<>();
            String table = expected.getKey();
            if (!table.matches("[A-Za-z_][A-Za-z0-9_]*")) {
                throw new SQLException("Unsafe table identifier in migration catalog: " + table);
            }
            try (Statement statement = connection.createStatement();
                 java.sql.ResultSet rs = statement.executeQuery("PRAGMA table_info('" + table + "')")) {
                while (rs.next()) columns.add(rs.getString("name").toLowerCase(java.util.Locale.ROOT));
            }
            for (String column : expected.getValue()) {
                if (!columns.contains(column.toLowerCase(java.util.Locale.ROOT))) {
                    throw new SQLException("SQLite is missing required Source Economy column '"
                            + table + "." + column + "'.");
                }
            }
        }
    }

    @Override public boolean supportsFileBackup() { return true; }
    @Override public boolean supportsSharedTransactions() { return false; }
}
