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
        Properties connectionProperties = new Properties();
        connectionProperties.putAll(properties);
        Connection connection = driver.connect(url, connectionProperties);
        if (connection == null) throw new SQLException(id() + " rejected the configured JDBC URL");
        try {
            configure(connection, false);
            return connection;
        } catch (SQLException | RuntimeException | Error failure) {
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
            case MARIADB -> 8;
            case SQLITE -> Integer.MAX_VALUE;
        };
        if (major < minimumMajor || major == minimumMajor && minor < minimumMinor) {
            throw new SQLException(id() + " server version " + version
                    + " is below the minimum supported version " + minimumMajor + "." + minimumMinor + ".");
        }
        if (dialect() == SqlDialect.MYSQL || dialect() == SqlDialect.MARIADB) {
            int patch = firstPatchVersion(version, major, minor);
            boolean checkEnforcementVersion = dialect() == SqlDialect.MYSQL
                    && major == 8 && minor == 0 && patch >= 0 && patch < 17;
            boolean ambiguousPatch = dialect() == SqlDialect.MYSQL
                    && patch < 0 && major == 8 && minor == 0;
            if (checkEnforcementVersion || ambiguousPatch) {
                throw new SQLException(id() + " server version " + version
                        + " cannot be confirmed to enforce CHECK constraints required by the economy schema.");
            }
        }
        // JDBC supportsIntegrityEnhancementFacility() describes deferred integrity
        // constraints, not whether this engine enforces the CHECK/FOREIGN KEY
        // constraints required by our schema. MySQL Connector/J reports false
        // here despite MySQL enforcing them; verify those capabilities directly
        // in verifyMigrationCapabilities()/verifySchema instead.
        if (!metadata.supportsTransactions() || !metadata.supportsSavepoints()
                || !metadata.supportsTransactionIsolationLevel(Connection.TRANSACTION_READ_COMMITTED)
                || !metadata.supportsSelectForUpdate() || !metadata.supportsGetGeneratedKeys()) {
            throw new SQLException(id() + " does not expose the required transaction, savepoint, READ_COMMITTED, row-lock and generated-key capabilities.");
        }
        if (!metadata.supportsAlterTableWithAddColumn()) {
            throw new SQLException(id() + " does not support ALTER TABLE ADD COLUMN required by schema migrations.");
        }
    }

    private void verifyStrictSqlMode(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement();
             java.sql.ResultSet rs = statement.executeQuery("SELECT @@SESSION.sql_mode")) {
            if (!rs.next()) throw new SQLException(id() + " did not return the active SQL mode.");
            String mode = rs.getString(1);
            boolean strict = false;
            if (mode != null) {
                for (String entry : mode.split(",")) {
                    String normalized = entry.trim();
                    if ("STRICT_TRANS_TABLES".equalsIgnoreCase(normalized)
                            || "STRICT_ALL_TABLES".equalsIgnoreCase(normalized)) {
                        strict = true;
                        break;
                    }
                }
            }
            if (!strict) {
                throw new SQLException(id() + " requires STRICT_TRANS_TABLES or STRICT_ALL_TABLES "
                        + "to reject silent truncation/coercion of persisted economy values.");
            }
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
        // Every physical connection (including per-thread readers) must use the same
        // isolation and integrity-enforcement contract; initialize() only configures
        // the startup writer connection.
        if (dialect() == SqlDialect.MARIADB) {
            // MariaDB exposes a session switch for CHECK enforcement.
            verifyCheckConstraintEnforcement(connection);
        }
        if (dialect() == SqlDialect.MYSQL || dialect() == SqlDialect.MARIADB) {
            // MySQL 8.0.17+ enforces CHECK constraints and supports the required DOUBLE casts; both
            // MySQL-family engines still require FK checks and strict value handling.
            verifyForeignKeyEnforcement(connection);
            verifyStrictSqlMode(connection);
        } else if (dialect() == SqlDialect.POSTGRESQL) {
            verifyPostgreSqlTriggerEnforcement(connection);
        }
        connection.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        if (connection.getTransactionIsolation() != Connection.TRANSACTION_READ_COMMITTED) {
            throw new SQLException(id() + " did not apply READ_COMMITTED transaction isolation to a new connection.");
        }
        connection.setReadOnly(readOnly);
    }


    @Override public void verifyMigrationCapabilities(Connection connection) throws SQLException {
        java.sql.DatabaseMetaData metadata = connection.getMetaData();
        String productName = metadata.getDatabaseProductName() == null ? ""
                : metadata.getDatabaseProductName().toLowerCase(java.util.Locale.ROOT);
        if (dialect() == SqlDialect.MYSQL && (!productName.contains("mysql") || productName.contains("mariadb"))
                || dialect() == SqlDialect.MARIADB && !productName.contains("mariadb")) {
            throw new SQLException(id() + " is connected to an unexpected database product: "
                    + metadata.getDatabaseProductName() + ".");
        }
        int major = metadata.getDatabaseMajorVersion();
        int minor = metadata.getDatabaseMinorVersion();
        int patch = metadata.getDatabaseProductVersion() == null ? 0
                : parseServerPatch(metadata.getDatabaseProductVersion());
        if (dialect() == SqlDialect.MYSQL) {
            if (major < 8 || major == 8 && minor == 0 && patch < 17) {
                throw new SQLException("MySQL 8.0.17 or newer is required for enforced CHECK constraints and "
                        + "the explicit DOUBLE casts used by the migration dialect; found "
                        + metadata.getDatabaseProductVersion() + ".");
            }
        } else if (major < 10 || major == 10 && minor < 8) {
            throw new SQLException("MariaDB 10.8 or newer is required for the supported migration dialect; found "
                    + metadata.getDatabaseProductVersion() + ".");
        }
        try (Statement statement = connection.createStatement();
             java.sql.ResultSet rs = statement.executeQuery(
                     "SELECT @@innodb_page_size,@@SESSION.innodb_strict_mode")) {
            if (!rs.next() || rs.getLong(1) < 16384 || rs.getInt(2) != 1) {
                throw new SQLException(id() + " requires InnoDB page size >=16 KiB and innodb_strict_mode=ON "
                        + "for full-length utf8mb4 index keys.");
            }
        }
        verifyForeignKeyEnforcement(connection);
        verifyCheckConstraintEnforcement(connection);
    }

    private static int parseServerPatch(String version) {
        java.util.regex.Matcher matcher = java.util.regex.Pattern
                .compile("^(?:\\d+\\.){2}(\\d+)").matcher(version.trim());
        if (!matcher.find()) return 0;
        try { return Integer.parseInt(matcher.group(1)); }
        catch (NumberFormatException invalid) { return 0; }
    }

    private void verifyCheckConstraintEnforcement(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement();
             java.sql.ResultSet rs = statement.executeQuery("SHOW VARIABLES LIKE 'check_constraint_checks'")) {
            if (rs.next()) {
                String value = rs.getString(2);
                if (!"ON".equalsIgnoreCase(value) && !"1".equals(value)) {
                    throw new SQLException(id() + " has CHECK constraint enforcement disabled for this session.");
                }
            } else if (dialect() == SqlDialect.MARIADB) {
                throw new SQLException("MariaDB did not expose check_constraint_checks; refusing to assume CHECK enforcement.");
            }
        } catch (SQLException failure) {
            if (failure.getMessage() != null
                    && failure.getMessage().contains("CHECK constraint enforcement disabled")) throw failure;
            throw new SQLException(id() + " cannot confirm CHECK constraint enforcement for this session.", failure);
        }
    }

    @Override public void verifySchema(Connection connection) throws SQLException {
        if (dialect() == SqlDialect.MYSQL || dialect() == SqlDialect.MARIADB) {
            verifyMigrationCapabilities(connection);
            verifySelectedCatalog(connection, "SELECT DATABASE()");
            Migrations.verifyMySqlOnlyPluginTables(connection);
            Migrations.verifyMySqlAuxiliaryObjectInventory(connection);
            verifyRequiredTables(connection, "SELECT table_name FROM information_schema.tables "
                    + "WHERE table_schema=DATABASE() AND table_type='BASE TABLE'");
            verifyRequiredColumns(connection, "SELECT table_name,column_name FROM information_schema.columns "
                    + "WHERE table_schema=DATABASE()");
            verifyMySqlColumnDefinitions(connection);
            verifyRequiredIndexes(connection, "SELECT table_name,index_name,MIN(non_unique) FROM information_schema.statistics "
                    + "WHERE table_schema=DATABASE() GROUP BY table_name,index_name");
            verifyMySqlUnexpectedIndexes(connection);
            verifyMySqlIndexDefinitions(connection);
            verifyRequiredIndexColumns(connection, "SELECT table_name,index_name,seq_in_index,column_name "
                    + "FROM information_schema.statistics WHERE table_schema=DATABASE() "
                    + "ORDER BY table_name,index_name,seq_in_index");
            verifyTransactionalStorageEngines(connection);
            verifyForeignKeyEnforcement(connection);
            verifyCaseSensitiveTextCollation(connection);
            verifyIndexedTextColumns(connection);
            verifyForeignKeyColumnCompatibility(connection);
            verifyRequiredForeignKeys(connection, "SELECT k.table_name,k.column_name,k.referenced_table_name,k.referenced_column_name "
                    + "FROM information_schema.key_column_usage k "
                    + "WHERE k.constraint_schema=DATABASE() AND k.referenced_table_schema=DATABASE() AND k.referenced_table_name IS NOT NULL");
            verifyMySqlForeignKeyActions(connection);
            verifyMySqlTriggers(connection);
            verifyMySqlCheckConstraints(connection);
        } else if (dialect() == SqlDialect.POSTGRESQL) {
            verifySelectedCatalog(connection, "SELECT current_schema()");
            verifyRequiredTables(connection, "SELECT table_name FROM information_schema.tables "
                    + "WHERE table_schema=current_schema() AND table_type='BASE TABLE'");
            verifyRequiredColumns(connection, "SELECT table_name,column_name FROM information_schema.columns "
                    + "WHERE table_schema=current_schema()");
            verifyPostgreSqlColumnTypes(connection);
            verifyRequiredIndexes(connection, "SELECT t.relname,i.relname,CASE WHEN x.indisunique THEN 0 ELSE 1 END "
                    + "FROM pg_index x JOIN pg_class i ON i.oid=x.indexrelid "
                    + "JOIN pg_class t ON t.oid=x.indrelid JOIN pg_namespace n ON n.oid=t.relnamespace "
                    + "WHERE n.nspname=current_schema()");
            verifyRequiredIndexColumns(connection, "SELECT t.relname,i.relname,k.ordinality,pg_get_indexdef(x.indexrelid,k.ordinality::integer,true) "
                    + "FROM pg_index x JOIN pg_class i ON i.oid=x.indexrelid "
                    + "JOIN pg_class t ON t.oid=x.indrelid JOIN pg_namespace n ON n.oid=t.relnamespace "
                    + "CROSS JOIN LATERAL unnest(x.indkey) WITH ORDINALITY AS k(attnum,ordinality) "
                    + "WHERE n.nspname=current_schema() ORDER BY t.relname,i.relname,k.ordinality");
            verifyPostgreSqlIndexPredicates(connection);
            verifyRequiredKeyConstraints(connection);
            verifyRequiredForeignKeys(connection, "SELECT tc.table_name,kcu.column_name,ccu.table_name,ccu.column_name "
                    + "FROM information_schema.table_constraints tc "
                    + "JOIN information_schema.key_column_usage kcu ON tc.constraint_catalog=kcu.constraint_catalog "
                    + "AND tc.constraint_schema=kcu.constraint_schema AND tc.table_name=kcu.table_name "
                    + "AND tc.constraint_name=kcu.constraint_name "
                    + "JOIN information_schema.constraint_column_usage ccu ON tc.constraint_catalog=ccu.constraint_catalog "
                    + "AND tc.constraint_schema=ccu.constraint_schema AND tc.constraint_name=ccu.constraint_name "
                    + "AND kcu.position_in_unique_constraint=ccu.ordinal_position "
                    + "WHERE tc.constraint_type='FOREIGN KEY' AND tc.constraint_schema=current_schema() AND ccu.table_schema=current_schema()");
            verifyPostgreSqlForeignKeyActions(connection);
            verifyRequiredCheckConstraints(connection);
            verifyPostgreSqlConstraints(connection);
        }
    }

    private void verifyRequiredTables(Connection connection, String query) throws SQLException {
        java.util.Set<String> actual = new java.util.HashSet<>();
        try (Statement statement = connection.createStatement();
             java.sql.ResultSet rs = statement.executeQuery(query)) {
            while (rs.next()) actual.add(rs.getString(1).toLowerCase(java.util.Locale.ROOT));
        }
        for (String expected : Migrations.expectedTableNames()) {
            if (!actual.contains(expected.toLowerCase(java.util.Locale.ROOT))) {
                throw new SQLException(id() + " is missing required Source Economy table '" + expected
                        + "'; refusing to start with an incomplete schema.");
            }
        }
    }

    private void verifyRequiredColumns(Connection connection, String query) throws SQLException {
        java.util.Map<String, java.util.Set<String>> actual = new java.util.HashMap<>();
        try (Statement statement = connection.createStatement();
             java.sql.ResultSet rs = statement.executeQuery(query)) {
            while (rs.next()) {
                String table = rs.getString(1).toLowerCase(java.util.Locale.ROOT);
                String column = rs.getString(2).toLowerCase(java.util.Locale.ROOT);
                actual.computeIfAbsent(table, ignored -> new java.util.HashSet<>()).add(column);
            }
        }
        for (java.util.Map.Entry<String, java.util.List<String>> expected : Migrations.expectedColumns().entrySet()) {
            java.util.Set<String> columns = actual.get(expected.getKey());
            if (columns == null) {
                throw new SQLException(id() + " is missing required table '" + expected.getKey() + "'.");
            }
            for (String column : expected.getValue()) {
                if (!columns.contains(column)) {
                    throw new SQLException(id() + " is missing required column '"
                            + expected.getKey() + "." + column + "'; refusing to start with an incomplete schema.");
                }
            }
        }
    }

    private void verifyRequiredIndexes(Connection connection, String query) throws SQLException {
        java.util.Map<String, String> actualTables = new java.util.HashMap<>();
        java.util.Map<String, Boolean> actualUnique = new java.util.HashMap<>();
        try (Statement statement = connection.createStatement();
             java.sql.ResultSet rs = statement.executeQuery(query)) {
            while (rs.next()) {
                String table = rs.getString(1).toLowerCase(java.util.Locale.ROOT);
                String name = rs.getString(2).toLowerCase(java.util.Locale.ROOT);
                String key = table + "." + name;
                actualTables.put(key, table);
                actualUnique.put(key, rs.getInt(3) == 0);
            }
        }
        java.util.Map<String, String> expectedTables = Migrations.expectedIndexTables();
        java.util.Set<String> expectedUnique = Migrations.expectedUniqueIndexTables().keySet();
        for (java.util.Map.Entry<String, String> expected : expectedTables.entrySet()) {
            String key = expected.getValue() + "." + expected.getKey();
            String actualTable = actualTables.get(key);
            boolean actualIsUnique = Boolean.TRUE.equals(actualUnique.get(key));
            boolean shouldBeUnique = expectedUnique.contains(expected.getKey());
            if (!expected.getValue().equals(actualTable) || actualIsUnique != shouldBeUnique) {
                throw new SQLException(id() + " has a missing or incompatible index '"
                        + expected.getKey() + "' on table '" + expected.getValue()
                        + "' (unique=" + shouldBeUnique + ").");
            }
        }
    }

    private void verifyPostgreSqlIndexPredicates(Connection connection) throws SQLException {
        java.util.Map<String, String> actual = new java.util.HashMap<>();
        String query = "SELECT i.relname,pg_get_expr(x.indpred,x.indrelid) FROM pg_index x "
                + "JOIN pg_class i ON i.oid=x.indexrelid JOIN pg_class t ON t.oid=x.indrelid "
                + "JOIN pg_namespace n ON n.oid=t.relnamespace "
                + "WHERE n.nspname=current_schema() AND x.indpred IS NOT NULL";
        try (Statement statement = connection.createStatement(); java.sql.ResultSet rs = statement.executeQuery(query)) {
            while (rs.next()) {
                String name = rs.getString(1).toLowerCase(java.util.Locale.ROOT);
                String predicate = rs.getString(2);
                if (actual.putIfAbsent(name, normalizeIndexPredicate(predicate)) != null) {
                    throw new SQLException("PostgreSQL contains duplicate partial-index names: " + name);
                }
            }
        }
        java.util.Map<String, String> expected = Migrations.expectedIndexPredicates();
        for (java.util.Map.Entry<String, java.util.List<String>> index : Migrations.expectedIndexColumns().entrySet()) {
            String name = index.getKey();
            String expectedPredicate = expected.get(name);
            String actualPredicate = actual.get(name);
            if (expectedPredicate == null ? actual.containsKey(name) : actualPredicate == null
                    || expectedPredicate != null && !normalizeIndexPredicate(expectedPredicate).equals(actualPredicate)) {
                throw new SQLException("PostgreSQL index predicate differs from the migration definition: " + name);
            }
        }
    }

    private static String normalizeIndexPredicate(String predicate) {
        String normalized = normalizeSqlFragment(predicate);
        while (hasSingleOuterParenthesisPair(normalized)) {
            normalized = normalized.substring(1, normalized.length() - 1).trim();
        }
        return normalized;
    }

    private static String normalizeIndexColumn(String column) {
        String normalized = normalizeSqlFragment(column);
        while (hasSingleOuterParenthesisPair(normalized)) {
            normalized = normalized.substring(1, normalized.length() - 1).trim();
        }
        return normalized;
    }

    /** Normalize SQL keywords without changing quoted identifiers or string literals. */
    private static String normalizeSqlFragment(String sql) {
        if (sql == null) return "";
        StringBuilder normalized = new StringBuilder(sql.length());
        char quote = 0;
        for (int i = 0; i < sql.length(); i++) {
            char ch = sql.charAt(i);
            if (quote != 0) {
                normalized.append(ch);
                if (ch == quote) {
                    if (i + 1 < sql.length() && sql.charAt(i + 1) == quote) {
                        normalized.append(sql.charAt(++i));
                    } else {
                        quote = 0;
                    }
                }
            } else if (ch == '\'' || ch == '"') {
                quote = ch;
                normalized.append(ch);
            } else if (Character.isWhitespace(ch)) {
                if (normalized.length() > 0 && normalized.charAt(normalized.length() - 1) != ' ') normalized.append(' ');
            } else {
                normalized.append(Character.toLowerCase(ch));
            }
        }
        return normalized.toString().trim();
    }

    private static boolean hasSingleOuterParenthesisPair(String expression) {
        if (expression.length() < 2 || expression.charAt(0) != '('
                || expression.charAt(expression.length() - 1) != ')') return false;
        int depth = 0;
        char quote = 0;
        for (int i = 0; i < expression.length(); i++) {
            char ch = expression.charAt(i);
            if (quote != 0) {
                if (ch == quote) {
                    if (i + 1 < expression.length() && expression.charAt(i + 1) == quote) i++;
                    else quote = 0;
                }
                continue;
            }
            if (ch == '\'' || ch == '"') quote = ch;
            else if (ch == '(') depth++;
            else if (ch == ')' && --depth == 0 && i < expression.length() - 1) return false;
            if (depth < 0) return false;
        }
        return depth == 0 && quote == 0;
    }

    private void verifyRequiredIndexColumns(Connection connection, String query) throws SQLException {
        java.util.Map<String, java.util.Map<Integer, String>> actual = new java.util.HashMap<>();
        try (Statement statement = connection.createStatement(); java.sql.ResultSet rs = statement.executeQuery(query)) {
            while (rs.next()) {
                String table = rs.getString(1).toLowerCase(java.util.Locale.ROOT);
                String index = rs.getString(2).toLowerCase(java.util.Locale.ROOT);
                String column = rs.getString(4);
                actual.computeIfAbsent(table + "." + index, ignored -> new java.util.TreeMap<>()).put(rs.getInt(3),
                        column == null ? "" : column.toLowerCase(java.util.Locale.ROOT));
            }
        }
        java.util.Map<String, java.util.List<String>> expectedIndexes = dialect() == SqlDialect.POSTGRESQL
                ? Migrations.expectedPostgreSqlIndexColumns() : Migrations.expectedIndexColumns();
        java.util.Map<String, String> expectedTables = Migrations.expectedIndexTables();
        for (java.util.Map.Entry<String, java.util.List<String>> expected : expectedIndexes.entrySet()) {
            String key = expectedTables.get(expected.getKey()) + "." + expected.getKey();
            java.util.Map<Integer, String> indexed = actual.get(key);
            java.util.List<String> columns = indexed == null ? java.util.List.of() : indexed.values().stream()
                    .map(RemoteJdbcStorageBackend::normalizeIndexColumn).toList();
            java.util.List<String> expectedColumns = expected.getValue().stream()
                    .map(RemoteJdbcStorageBackend::normalizeIndexColumn).toList();
            if (!expectedColumns.equals(columns)) throw new SQLException(id() + " has a missing or incompatible index column order for '"
                    + expected.getKey() + "': expected " + expectedColumns + " but found " + columns + ".");
        }
    }
    private void verifySelectedCatalog(Connection connection, String query) throws SQLException {
        try (Statement statement = connection.createStatement();
             java.sql.ResultSet rs = statement.executeQuery(query)) {
            if (!rs.next() || rs.getString(1) == null || rs.getString(1).isBlank()) {
                throw new SQLException(id() + " has no selected database/schema; refusing to verify an ambiguous catalog.");
            }
        }
    }

    private void verifyForeignKeyEnforcement(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement();
             java.sql.ResultSet rs = statement.executeQuery("SELECT @@SESSION.foreign_key_checks")) {
            if (!rs.next() || rs.getInt(1) != 1) {
                throw new SQLException(id() + " has foreign-key enforcement disabled for this session.");
            }
        }
    }

    private void verifyPostgreSqlTriggerEnforcement(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement();
             java.sql.ResultSet rs = statement.executeQuery("SHOW session_replication_role")) {
            if (!rs.next() || !"origin".equalsIgnoreCase(rs.getString(1))) {
                throw new SQLException("PostgreSQL session_replication_role must be 'origin'; "
                        + "replica mode can bypass Source Economy integrity triggers.");
            }
        }
    }

    private void verifyRequiredForeignKeys(Connection connection, String query) throws SQLException {
        java.util.Set<String> actual = new java.util.HashSet<>();
        try (Statement statement = connection.createStatement();
             java.sql.ResultSet rs = statement.executeQuery(query)) {
            while (rs.next()) {
                actual.add(rs.getString(1).toLowerCase(java.util.Locale.ROOT) + "."
                        + rs.getString(2).toLowerCase(java.util.Locale.ROOT) + "->"
                        + rs.getString(3).toLowerCase(java.util.Locale.ROOT) + "."
                        + rs.getString(4).toLowerCase(java.util.Locale.ROOT));
            }
        }
        java.util.Set<String> expectedKeys = new java.util.HashSet<>();
        for (Migrations.ForeignKey expected : Migrations.expectedForeignKeys()) {
            String key = expected.table() + "." + expected.column() + "->"
                    + expected.referencedTable() + "." + expected.referencedColumn();
            expectedKeys.add(key);
            if (!actual.contains(key)) {
                throw new SQLException(id() + " is missing required foreign key "
                        + expected.table() + "." + expected.column() + " -> "
                        + expected.referencedTable() + "." + expected.referencedColumn() + ".");
            }
        }
        java.util.Set<String> pluginTables = Migrations.expectedPostgreSqlColumnDefinitions().keySet();
        for (String key : actual) {
            String table = key.substring(0, key.indexOf('.'));
            if (pluginTables.contains(table) && !expectedKeys.contains(key)) {
                throw new SQLException(id() + " contains an unexpected foreign key on plugin table: " + key + ".");
            }
        }
    }




    private void verifyMySqlIndexDefinitions(Connection connection) throws SQLException {
        java.util.Map<String, MySqlMigrationDialect.IndexDefinition> expected =
                Migrations.expectedMySqlIndexDefinitions();
        for (MySqlMigrationDialect.IndexDefinition definition : expected.values()) {
            if (!MySqlMigrationDialect.indexExistsAndMatches(connection, definition)) {
                throw new SQLException(id() + " is missing required index '" + definition.name()
                        + "' on table '" + definition.table() + "'.");
            }
        }
    }

    private void verifyMySqlCheckConstraints(Connection connection) throws SQLException {
        java.util.Map<String, Migrations.CheckConstraint> expected = new java.util.HashMap<>();
        for (Migrations.CheckConstraint check : Migrations.expectedCheckConstraints()) {
            expected.put(check.table() + "." + check.name(), check);
        }
        java.util.Set<String> remaining = new java.util.HashSet<>(expected.keySet());
        String query = "SELECT tc.table_name,tc.constraint_name FROM information_schema.table_constraints tc "
                + "WHERE tc.constraint_schema=DATABASE() AND tc.constraint_type='CHECK' "
                + "AND tc.table_name IN " + expectedPluginTableList();
        try (Statement statement = connection.createStatement(); java.sql.ResultSet rs = statement.executeQuery(query)) {
            while (rs.next()) {
                String table = rs.getString(1).toLowerCase(java.util.Locale.ROOT);
                String name = rs.getString(2).toLowerCase(java.util.Locale.ROOT);
                String key = table + "." + name;
                Migrations.CheckConstraint definition = expected.get(key);
                if (definition == null) {
                    throw new SQLException(id() + " contains an unexpected CHECK constraint '" + key + "'.");
                }
                if (!MySqlMigrationDialect.checkConstraintExistsAndMatches(connection, table, name,
                        definition.expression())) {
                    throw new SQLException(id() + " is missing required CHECK constraint '" + key + "'.");
                }
                remaining.remove(key);
            }
        }
        if (!remaining.isEmpty()) {
            throw new SQLException(id() + " is missing required MySQL/MariaDB CHECK constraints: "
                    + remaining + ".");
        }
    }

    private void verifyMySqlTriggers(Connection connection) throws SQLException {
        java.util.Map<String, String> expected = Migrations.expectedMySqlTriggerStatements();
        java.util.Set<String> remaining = new java.util.HashSet<>(expected.keySet());
        String query = "SELECT trigger_name,event_object_table FROM information_schema.triggers "
                + "WHERE trigger_schema=DATABASE() AND event_object_table IN " + expectedPluginTableList();
        try (Statement statement = connection.createStatement(); java.sql.ResultSet rs = statement.executeQuery(query)) {
            while (rs.next()) {
                String name = rs.getString(1);
                String table = rs.getString(2);
                String definition = expected.get(name);
                if (definition == null) {
                    throw new SQLException(id() + " contains unexpected trigger '" + name
                            + "' on plugin table '" + table + "'.");
                }
                if (!MySqlMigrationDialect.triggerExistsAndMatches(connection, definition)) {
                    throw new SQLException(id() + " is missing or has a divergent trigger '" + name + "'.");
                }
                remaining.remove(name);
            }
        }
        if (!remaining.isEmpty()) {
            throw new SQLException(id() + " is missing required MySQL/MariaDB triggers: " + remaining + ".");
        }
    }

    private void verifyMySqlForeignKeyActions(Connection connection) throws SQLException {
        java.util.List<Migrations.ForeignKey> actual = new java.util.ArrayList<>();
        String query = "SELECT k.table_name,k.column_name,k.referenced_table_name,k.referenced_column_name,"
                + "r.delete_rule,r.update_rule FROM information_schema.key_column_usage k "
                + "JOIN information_schema.referential_constraints r "
                + "ON r.constraint_schema=k.constraint_schema AND r.table_name=k.table_name "
                + "AND r.constraint_name=k.constraint_name "
                + "WHERE k.constraint_schema=DATABASE() AND k.table_name IN " + expectedPluginTableList() + " "
                + "AND k.referenced_table_name IS NOT NULL";
        try (Statement statement = connection.createStatement();
             java.sql.ResultSet rs = statement.executeQuery(query)) {
            while (rs.next()) {
                Migrations.ForeignKey found = new Migrations.ForeignKey(
                        rs.getString(1).toLowerCase(java.util.Locale.ROOT),
                        rs.getString(2).toLowerCase(java.util.Locale.ROOT),
                        rs.getString(3).toLowerCase(java.util.Locale.ROOT),
                        rs.getString(4).toLowerCase(java.util.Locale.ROOT),
                        mysqlForeignKeyActionCode(rs.getString(5)),
                        mysqlForeignKeyActionCode(rs.getString(6)));
                if (actual.stream().anyMatch(existing ->
                        existing.table().equals(found.table()) && existing.column().equals(found.column())
                                && existing.referencedTable().equals(found.referencedTable())
                                && existing.referencedColumn().equals(found.referencedColumn()))) {
                    throw new SQLException(id() + " contains duplicate foreign-key definitions on "
                            + found.table() + "." + found.column() + ".");
                }
                actual.add(found);
            }
        }
        java.util.Set<Migrations.ForeignKey> expected = new java.util.HashSet<>(Migrations.expectedForeignKeys());
        for (Migrations.ForeignKey key : expected) {
            boolean found = actual.stream().anyMatch(candidate ->
                    candidate.table().equals(key.table()) && candidate.column().equals(key.column())
                            && candidate.referencedTable().equals(key.referencedTable())
                            && candidate.referencedColumn().equals(key.referencedColumn())
                            && mysqlActionsEquivalent(key.deleteAction(), candidate.deleteAction())
                            && mysqlActionsEquivalent(key.updateAction(), candidate.updateAction()));
            if (!found) {
                throw new SQLException(id() + " has missing or incompatible foreign-key actions for "
                        + key.table() + "." + key.column() + " -> " + key.referencedTable() + "."
                        + key.referencedColumn() + ".");
            }
        }
        for (Migrations.ForeignKey found : actual) {
            boolean known = expected.stream().anyMatch(key ->
                    key.table().equals(found.table()) && key.column().equals(found.column())
                            && key.referencedTable().equals(found.referencedTable())
                            && key.referencedColumn().equals(found.referencedColumn()));
            if (!known) {
                throw new SQLException(id() + " contains an unexpected foreign key on plugin table "
                        + found.table() + "." + found.column() + ".");
            }
        }
    }

    private static String mysqlForeignKeyActionCode(String action) throws SQLException {
        if (action == null) throw new SQLException("MySQL-family server returned a null foreign-key action.");
        return switch (action.trim().toUpperCase(java.util.Locale.ROOT).replaceAll("\\s+", " ")) {
            case "NO ACTION" -> "a";
            case "RESTRICT" -> "r";
            case "CASCADE" -> "c";
            case "SET NULL" -> "n";
            case "SET DEFAULT" -> "d";
            default -> throw new SQLException("Unsupported MySQL-family foreign-key action: " + action);
        };
    }

    private static boolean mysqlActionsEquivalent(String expected, String actual) {
        // InnoDB reports RESTRICT for an omitted NO ACTION clause; both are immediate
        // rejection semantics for this schema because no deferrable constraints exist.
        return expected.equals(actual) || "a".equals(expected) && "r".equals(actual);
    }

    private void verifyPostgreSqlForeignKeyActions(Connection connection) throws SQLException {
        java.util.Set<Migrations.ForeignKey> actual = new java.util.HashSet<>();
        String query = "SELECT src.relname,srcatt.attname,dst.relname,dstatt.attname,"
                + "con.confdeltype::text,con.confupdtype::text,con.confmatchtype::text "
                + "FROM pg_constraint con "
                + "JOIN pg_class src ON src.oid=con.conrelid "
                + "JOIN pg_namespace n ON n.oid=src.relnamespace "
                + "JOIN pg_class dst ON dst.oid=con.confrelid "
                + "CROSS JOIN LATERAL generate_subscripts(con.conkey,1) AS k(position) "
                + "JOIN pg_attribute srcatt ON srcatt.attrelid=src.oid AND srcatt.attnum=con.conkey[k.position] "
                + "JOIN pg_attribute dstatt ON dstatt.attrelid=dst.oid AND dstatt.attnum=con.confkey[k.position] "
                + "WHERE n.nspname=current_schema() AND con.contype='f'";
        try (Statement statement = connection.createStatement(); java.sql.ResultSet rs = statement.executeQuery(query)) {
            while (rs.next()) {
                if (!"s".equals(rs.getString(7))) {
                    throw new SQLException("PostgreSQL foreign key on " + rs.getString(1) + "."
                            + rs.getString(2) + " must use MATCH SIMPLE to preserve SQLite semantics.");
                }
                actual.add(new Migrations.ForeignKey(
                        rs.getString(1).toLowerCase(java.util.Locale.ROOT),
                        rs.getString(2).toLowerCase(java.util.Locale.ROOT),
                        rs.getString(3).toLowerCase(java.util.Locale.ROOT),
                        rs.getString(4).toLowerCase(java.util.Locale.ROOT),
                        rs.getString(5), rs.getString(6)));
            }
        }
        java.util.Set<Migrations.ForeignKey> expected = new java.util.HashSet<>(Migrations.expectedForeignKeys());
        for (Migrations.ForeignKey key : expected) {
            if (!actual.contains(key)) {
                throw new SQLException("PostgreSQL foreign-key actions differ from the migration definition for "
                        + key.table() + "." + key.column() + " -> "
                        + key.referencedTable() + "." + key.referencedColumn()
                        + " (ON DELETE " + key.deleteAction() + ", ON UPDATE " + key.updateAction() + ").");
            }
        }
        java.util.Set<String> pluginTables = Migrations.expectedPostgreSqlColumnDefinitions().keySet();
        for (Migrations.ForeignKey key : actual) {
            if (pluginTables.contains(key.table()) && !expected.contains(key)) {
                throw new SQLException("PostgreSQL contains an unexpected foreign-key definition on plugin table: "
                        + key.table() + "." + key.column() + " -> " + key.referencedTable() + "."
                        + key.referencedColumn() + ".");
            }
        }
    }

    private static String expectedPluginTableList() throws SQLException {
        java.util.Set<String> tables = Migrations.expectedColumns().keySet();
        if (tables.isEmpty()) throw new SQLException("Migration catalog contains no plugin tables.");
        java.util.List<String> literals = new java.util.ArrayList<>();
        for (String table : tables) {
            if (table == null || !table.matches("[A-Za-z_][A-Za-z0-9_]*")) {
                throw new SQLException("Migration catalog contains an unsafe table identifier.");
            }
            literals.add("'" + table + "'");
        }
        return "(" + String.join(",", literals) + ")";
    }

    private void verifyTransactionalStorageEngines(Connection connection) throws SQLException {
        String sql = "SELECT table_name, engine, row_format FROM information_schema.tables "
                + "WHERE table_schema=DATABASE() AND table_type='BASE TABLE' "
                + "AND table_name IN " + expectedPluginTableList() + " "
                + "AND (engine IS NULL OR UPPER(engine)<>'INNODB' OR UPPER(row_format)<>'DYNAMIC') LIMIT 1";
        try (Statement statement = connection.createStatement();
             java.sql.ResultSet rs = statement.executeQuery(sql)) {
            if (rs.next()) {
                throw new SQLException(id() + " requires InnoDB with ROW_FORMAT=DYNAMIC for every economy table; "
                        + rs.getString(1) + " uses " + rs.getString(2) + "/" + rs.getString(3) + ".");
            }
        }
    }

    private void verifyCaseSensitiveTextCollation(Connection connection) throws SQLException {
        // SQLite's default TEXT equality is byte-sensitive and does not ignore
        // trailing spaces. MySQL exposes PAD_ATTRIBUTE; MariaDB 10.8 does not,
        // so verify its required utf8mb4_nopad_bin collation behavior directly.
        String product = connection.getMetaData().getDatabaseProductName();
        boolean mariaDb = product != null
                && product.toLowerCase(java.util.Locale.ROOT).contains("mariadb");
        if (mariaDb) {
            String collation = "utf8mb4_nopad_bin";
            String behavior = "SELECT "
                    + "(_utf8mb4'a ' COLLATE " + collation + ") = (_utf8mb4'a' COLLATE " + collation + "),"
                    + "(_utf8mb4'A' COLLATE " + collation + ") = (_utf8mb4'a' COLLATE " + collation + "),"
                    + "(_utf8mb4'e' COLLATE " + collation + ") = (_utf8mb4'é' COLLATE " + collation + ")";
            try (Statement statement = connection.createStatement();
                 java.sql.ResultSet rs = statement.executeQuery(behavior)) {
                if (!rs.next() || rs.getInt(1) != 0 || rs.getInt(2) != 0 || rs.getInt(3) != 0) {
                    throw new SQLException("MariaDB utf8mb4_nopad_bin does not preserve byte-exact, case-sensitive, NO PAD equality.");
                }
            } catch (SQLException failure) {
                throw new SQLException(id() + " cannot verify MariaDB byte-exact NO PAD binary collation behavior; refusing startup.", failure);
            }

            String sql = "SELECT c.table_name,c.column_name,c.collation_name "
                    + "FROM information_schema.columns c "
                    + "WHERE c.table_schema=DATABASE() AND c.table_name IN " + expectedPluginTableList() + " "
                    + "AND c.collation_name IS NOT NULL "
                    + "AND LOWER(c.collation_name)<>'utf8mb4_nopad_bin' LIMIT 1";
            try (Statement statement = connection.createStatement();
                 java.sql.ResultSet rs = statement.executeQuery(sql)) {
                if (rs.next()) {
                    throw new SQLException(id() + " requires utf8mb4_nopad_bin on plugin text columns; "
                            + rs.getString(1) + "." + rs.getString(2) + " uses " + rs.getString(3) + ".");
                }
            } catch (SQLException failure) {
                throw new SQLException(id() + " cannot confirm MariaDB plugin-column binary NO PAD collations; refusing startup.", failure);
            }
            return;
        }

        String sql = "SELECT c.table_name,c.column_name,c.collation_name,co.pad_attribute "
                + "FROM information_schema.columns c "
                + "JOIN information_schema.collations co ON co.collation_name=c.collation_name "
                + "WHERE c.table_schema=DATABASE() AND c.table_name IN " + expectedPluginTableList() + " "
                + "AND c.collation_name IS NOT NULL "
                + "AND (RIGHT(LOWER(c.collation_name),4)<>'_bin' OR COALESCE(UPPER(co.pad_attribute),'')<>'NO PAD') LIMIT 1";
        try (Statement statement = connection.createStatement();
             java.sql.ResultSet rs = statement.executeQuery(sql)) {
            if (rs.next()) {
                throw new SQLException(id() + " requires byte-exact NO PAD binary text collations to preserve SQLite key semantics; "
                        + rs.getString(1) + "." + rs.getString(2) + " uses " + rs.getString(3)
                        + " (" + rs.getString(4) + ").");
            }
        } catch (SQLException failure) {
            throw new SQLException(id() + " cannot confirm byte-exact NO PAD binary text collation; refusing startup.", failure);
        }
    }

    private void verifyIndexedTextColumns(Connection connection) throws SQLException {
        String sql = "SELECT DISTINCT c.table_name,c.column_name,c.data_type "
                + "FROM information_schema.columns c "
                + "JOIN information_schema.statistics s ON s.table_schema=c.table_schema "
                + "AND s.table_name=c.table_name AND s.column_name=c.column_name "
                + "WHERE c.table_schema=DATABASE() AND c.table_name IN " + expectedPluginTableList() + " "
                + "AND s.non_unique=0 "
                + "AND (c.data_type IN ('text','tinytext','mediumtext','longtext') OR s.sub_part IS NOT NULL) LIMIT 1";
        try (Statement statement = connection.createStatement();
             java.sql.ResultSet rs = statement.executeQuery(sql)) {
            if (rs.next()) {
                throw new SQLException(id() + " cannot preserve full-key uniqueness on TEXT column "
                        + rs.getString(1) + "." + rs.getString(2) + "; use a bounded VARCHAR with a verified length.");
            }
        }
    }

    private void verifyForeignKeyColumnCompatibility(Connection connection) throws SQLException {
        String sql = "SELECT k.table_name,k.column_name,k.referenced_table_name,k.referenced_column_name "
                + "FROM information_schema.key_column_usage k "
                + "JOIN information_schema.columns c ON c.table_schema=k.constraint_schema "
                + "AND c.table_name=k.table_name AND c.column_name=k.column_name "
                + "JOIN information_schema.columns r ON r.table_schema=k.referenced_table_schema "
                + "AND r.table_name=k.referenced_table_name AND r.column_name=k.referenced_column_name "
                + "WHERE k.constraint_schema=DATABASE() AND k.table_name IN " + expectedPluginTableList() + " "
                + "AND k.referenced_table_name IS NOT NULL "
                + "AND (c.column_type<>r.column_type OR NOT (c.collation_name <=> r.collation_name)) LIMIT 1";
        try (Statement statement = connection.createStatement();
             java.sql.ResultSet rs = statement.executeQuery(sql)) {
            if (rs.next()) {
                throw new SQLException(id() + " found incompatible foreign-key column definitions: "
                        + rs.getString(1) + "." + rs.getString(2) + " references "
                        + rs.getString(3) + "." + rs.getString(4) + ".");
            }
        }
    }

    private void verifyMySqlColumnDefinitions(Connection connection) throws SQLException {
        record ActualColumn(String type, String columnType, boolean notNull, String defaultExpression, boolean identity) {}
        java.util.Map<String, java.util.Map<String, ActualColumn>> actual = new java.util.HashMap<>();
        java.util.Map<String, java.util.List<String>> actualOrder = new java.util.HashMap<>();
        String query = "SELECT table_name,column_name,data_type,column_type,is_nullable,column_default,extra,ordinal_position "
                + "FROM information_schema.columns WHERE table_schema=DATABASE() "
                + "AND table_name IN " + expectedPluginTableList() + " ORDER BY table_name,ordinal_position";
        try (Statement statement = connection.createStatement(); java.sql.ResultSet rs = statement.executeQuery(query)) {
            while (rs.next()) {
                String table = rs.getString(1).toLowerCase(java.util.Locale.ROOT);
                String column = rs.getString(2).toLowerCase(java.util.Locale.ROOT);
                String type = rs.getString(3).toLowerCase(java.util.Locale.ROOT);
                String columnType = rs.getString(4).toLowerCase(java.util.Locale.ROOT);
                boolean notNull = "NO".equalsIgnoreCase(rs.getString(5));
                String defaultExpression = rs.getString(6);
                String extra = rs.getString(7);
                boolean identity = extra != null && extra.toLowerCase(java.util.Locale.ROOT).contains("auto_increment");
                actual.computeIfAbsent(table, ignored -> new java.util.HashMap<>())
                        .put(column, new ActualColumn(type, columnType, notNull, defaultExpression, identity));
                actualOrder.computeIfAbsent(table, ignored -> new java.util.ArrayList<>()).add(column);
            }
        }
        java.util.Map<String, java.util.Map<String, Migrations.PostgreSqlColumnDefinition>> expected =
                Migrations.expectedPostgreSqlColumnDefinitions();
        for (java.util.Map.Entry<String, java.util.Map<String, Migrations.PostgreSqlColumnDefinition>> table
                : expected.entrySet()) {
            java.util.Map<String, ActualColumn> actualColumns = actual.getOrDefault(table.getKey(), java.util.Map.of());
            java.util.List<String> expectedOrder = new java.util.ArrayList<>(table.getValue().keySet());
            java.util.List<String> foundOrder = actualOrder.getOrDefault(table.getKey(), java.util.List.of());
            if (!expectedOrder.equals(foundOrder)) {
                throw new SQLException(id() + " has incompatible column order for table " + table.getKey() + ".");
            }
            for (java.util.Map.Entry<String, Migrations.PostgreSqlColumnDefinition> column : table.getValue().entrySet()) {
                ActualColumn found = actualColumns.get(column.getKey());
                Migrations.PostgreSqlColumnDefinition definition = column.getValue();
                if (found == null) {
                    throw new SQLException(id() + " is missing column " + table.getKey() + "." + column.getKey() + ".");
                }
                boolean indexedText = "text".equals(definition.type())
                        && isExpectedIndexedTextColumn(table.getKey(), column.getKey());
                int requiredKeyLength = "meta".equalsIgnoreCase(table.getKey())
                        && "key".equalsIgnoreCase(column.getKey()) ? 191 : 254;
                boolean incompatibleTextShape = "text".equals(definition.type())
                        && (indexedText
                            ? !"varchar".equals(found.type())
                                || !mysqlVarcharLengthEquals(found.columnType(), requiredKeyLength)
                            : !"longtext".equals(found.type()));
                if (!mysqlTypeMatches(definition.type(), found.type())
                        || found.columnType().contains("unsigned") || incompatibleTextShape) {
                    throw new SQLException(id() + " has incompatible type for " + table.getKey() + "." + column.getKey()
                            + ": expected " + definition.type() + " with signed numeric/full identifier capacity but found "
                            + found.columnType() + ".");
                }
                if (definition.notNull() != found.notNull()) {
                    throw new SQLException(id() + " has incompatible nullability for "
                            + table.getKey() + "." + column.getKey() + ".");
                }
                if (definition.identity() != found.identity()) {
                    throw new SQLException(id() + " has incompatible AUTO_INCREMENT identity for "
                            + table.getKey() + "." + column.getKey() + ".");
                }
                String expectedDefault = normalizeMySqlDefault(definition.defaultExpression(), definition.type());
                String actualDefault = normalizeMySqlDefault(found.defaultExpression(), definition.type());
                if (actualDefault.isEmpty() && !expectedDefault.isEmpty()
                        && "text".equalsIgnoreCase(definition.type())) {
                    // MySQL 8.0.13+ stores TEXT defaults as expressions. On
                    // MySQL 8.0.17 COLUMN_DEFAULT may be NULL even though the
                    // default is present in the authoritative CREATE TABLE DDL.
                    actualDefault = MySqlMigrationDialect.showCreateDefault(
                            connection, table.getKey(), column.getKey(), definition.type());
                }
                if (!expectedDefault.equals(actualDefault)) {
                    throw new SQLException(id() + " has incompatible default for "
                            + table.getKey() + "." + column.getKey() + ": expected "
                            + expectedDefault + " but found " + actualDefault + ".");
                }
            }
            if (actualColumns.size() != table.getValue().size()) {
                java.util.Set<String> unexpected = new java.util.HashSet<>(actualColumns.keySet());
                unexpected.removeAll(table.getValue().keySet());
                if (!unexpected.isEmpty()) {
                    throw new SQLException(id() + " contains unexpected columns on plugin table "
                            + table.getKey() + ": " + unexpected + ".");
                }
            }
        }
    }

    private static boolean isExpectedIndexedTextColumn(String table, String column) {
        String normalizedTable = table.toLowerCase(java.util.Locale.ROOT);
        String normalizedColumn = column.toLowerCase(java.util.Locale.ROOT);
        for (Migrations.KeyConstraint key : Migrations.expectedKeyConstraints()) {
            if (key.table().equalsIgnoreCase(normalizedTable)
                    && key.columns().stream().anyMatch(value -> value.equalsIgnoreCase(normalizedColumn))) return true;
        }
        for (Migrations.ForeignKey foreignKey : Migrations.expectedForeignKeys()) {
            if (foreignKey.table().equalsIgnoreCase(normalizedTable)
                    && foreignKey.column().equalsIgnoreCase(normalizedColumn)
                    || foreignKey.referencedTable().equalsIgnoreCase(normalizedTable)
                    && foreignKey.referencedColumn().equalsIgnoreCase(normalizedColumn)) return true;
        }
        java.util.Map<String, String> tables = Migrations.expectedIndexTables();
        java.util.Map<String, java.util.List<String>> columns = Migrations.expectedIndexColumns();
        for (java.util.Map.Entry<String, String> index : tables.entrySet()) {
            if (!index.getValue().equalsIgnoreCase(normalizedTable)) continue;
            for (String indexed : columns.getOrDefault(index.getKey(), java.util.List.of())) {
                if (indexed.equalsIgnoreCase(normalizedColumn)) return true;
            }
        }
        return false;
    }

    private static boolean mysqlVarcharLengthEquals(String columnType, int expected) {
        java.util.regex.Matcher length = java.util.regex.Pattern.compile("(?i)^varchar\\((\\d+)\\)").matcher(columnType);
        return length.find() && Integer.parseInt(length.group(1)) >= expected;
    }

    private static boolean mysqlTypeMatches(String expected, String actual) {
        return switch (expected) {
            case "text" -> java.util.Set.of("varchar", "text", "mediumtext", "longtext").contains(actual);
            case "bigint" -> "bigint".equals(actual);
            case "double precision" -> "double".equals(actual);
            default -> false;
        };
    }

    private static String normalizeMySqlDefault(String expression, String type) {
        if (expression == null || "NULL".equalsIgnoreCase(expression.trim())) return "";
        if ("text".equals(type)) {
            String value = expression.trim();
            while (hasSingleOuterParenthesisPair(value)) {
                value = value.substring(1, value.length() - 1).trim();
            }
            if (value.length() >= 2 && value.charAt(0) == '\'' && value.charAt(value.length() - 1) == '\'') {
                value = value.substring(1, value.length() - 1).replace("''", "'");
            }
            return value;
        }
        return normalizeColumnDefault(expression, type);
    }

    private void verifyMySqlUnexpectedIndexes(Connection connection) throws SQLException {
        record ActualIndex(String table, String name, boolean unique, java.util.List<String> columns) {}
        java.util.Map<String, java.util.List<String>> columnsByIndex = new java.util.LinkedHashMap<>();
        java.util.Map<String, String> tableByIndex = new java.util.HashMap<>();
        java.util.Map<String, Boolean> uniqueByIndex = new java.util.HashMap<>();
        String query = "SELECT table_name,index_name,seq_in_index,column_name,non_unique "
                + "FROM information_schema.statistics WHERE table_schema=DATABASE() "
                + "AND table_name IN " + expectedPluginTableList()
                + " ORDER BY table_name,index_name,seq_in_index";
        try (Statement statement = connection.createStatement(); java.sql.ResultSet rs = statement.executeQuery(query)) {
            while (rs.next()) {
                String table = rs.getString(1).toLowerCase(java.util.Locale.ROOT);
                String name = rs.getString(2).toLowerCase(java.util.Locale.ROOT);
                String key = table + "." + name;
                tableByIndex.put(key, table);
                uniqueByIndex.put(key, rs.getInt(5) == 0);
                columnsByIndex.computeIfAbsent(key, ignored -> new java.util.ArrayList<>())
                        .add(rs.getString(4) == null ? "" : rs.getString(4).toLowerCase(java.util.Locale.ROOT));
            }
        }
        java.util.Map<String, String> expectedIndexTables = Migrations.expectedIndexTables();
        java.util.List<Migrations.KeyConstraint> expectedKeys = Migrations.expectedKeyConstraints();
        java.util.Set<String> acceptedKeySignatures = new java.util.HashSet<>();
        for (Migrations.KeyConstraint key : expectedKeys) {
            acceptedKeySignatures.add(key.kind() + "|" + key.table() + "|" + String.join(",", key.columns()));
        }
        java.util.Set<String> actualKeySignatures = new java.util.HashSet<>();
        for (java.util.Map.Entry<String, java.util.List<String>> entry : columnsByIndex.entrySet()) {
            String key = entry.getKey();
            String table = tableByIndex.get(key);
            String name = key.substring(key.indexOf('.') + 1);
            boolean unique = Boolean.TRUE.equals(uniqueByIndex.get(key));
            java.util.List<String> columns = entry.getValue();
            if ("primary".equals(name)) {
                String signature = "p|" + table + "|" + String.join(",", columns);
                if (!acceptedKeySignatures.contains(signature)) {
                    throw new SQLException(id() + " has an unexpected PRIMARY index on " + table + columns + ".");
                }
                if (!actualKeySignatures.add(signature)) {
                    throw new SQLException(id() + " has duplicate primary-key index metadata for " + table + columns + ".");
                }
                continue;
            }
            String expectedTable = expectedIndexTables.get(name);
            if (expectedTable != null) {
                if (!expectedTable.equals(table)) {
                    throw new SQLException(id() + " has index " + name + " on unexpected table " + table + ".");
                }
                continue;
            }
            if (unique) {
                String signature = "u|" + table + "|" + String.join(",", columns);
                if (!acceptedKeySignatures.contains(signature)) {
                    throw new SQLException(id() + " contains an unexpected UNIQUE index on " + table + columns + ".");
                }
                if (!actualKeySignatures.add(signature)) {
                    throw new SQLException(id() + " contains duplicate UNIQUE indexes on " + table + columns + ".");
                }
                continue;
            }
            if (isImplicitForeignKeyIndex(table, name, columns)) continue;
            throw new SQLException(id() + " contains an unexpected index on plugin table " + table + "." + name + ".");
        }
        for (Migrations.KeyConstraint expected : expectedKeys) {
            String signature = expected.kind() + "|" + expected.table() + "|" + String.join(",", expected.columns());
            if (!actualKeySignatures.contains(signature)) {
                throw new SQLException(id() + " is missing required "
                        + ("p".equals(expected.kind()) ? "PRIMARY KEY " : "UNIQUE constraint ")
                        + expected.table() + expected.columns() + ".");
            }
        }
    }

    private static boolean isImplicitForeignKeyIndex(String table, String name, java.util.List<String> columns) {
        if (columns.size() != 1) return false;
        for (Migrations.ForeignKey foreignKey : Migrations.expectedForeignKeys()) {
            if (!foreignKey.table().equalsIgnoreCase(table)
                    || !foreignKey.column().equalsIgnoreCase(columns.get(0))) continue;
            String generatedConstraintName = "fk_" + table + "_" + foreignKey.column();
            if (name.equalsIgnoreCase(foreignKey.column())
                    || name.equalsIgnoreCase(generatedConstraintName)) return true;
        }
        return false;
    }

    private void verifyPostgreSqlColumnTypes(Connection connection) throws SQLException {
        record ActualColumn(String type, boolean notNull, String defaultExpression,
                            boolean identity, String identityGeneration) {}
        java.util.Map<String, java.util.Map<String, ActualColumn>> actual = new java.util.HashMap<>();
        String query = "SELECT table_name,column_name,data_type,is_nullable,column_default,is_identity,identity_generation "
                + "FROM information_schema.columns WHERE table_schema=current_schema()";
        try (Statement statement = connection.createStatement(); java.sql.ResultSet rs = statement.executeQuery(query)) {
            while (rs.next()) {
                String table = rs.getString(1).toLowerCase(java.util.Locale.ROOT);
                String column = rs.getString(2).toLowerCase(java.util.Locale.ROOT);
                String type = rs.getString(3).toLowerCase(java.util.Locale.ROOT);
                boolean notNull = "NO".equalsIgnoreCase(rs.getString(4));
                String defaultExpression = rs.getString(5);
                boolean identity = "YES".equalsIgnoreCase(rs.getString(6));
                String generation = rs.getString(7);
                actual.computeIfAbsent(table, ignored -> new java.util.HashMap<>())
                        .put(column, new ActualColumn(type, notNull, defaultExpression, identity, generation));
            }
        }
        java.util.Map<String, java.util.Map<String, Migrations.PostgreSqlColumnDefinition>> expectedColumns =
                Migrations.expectedPostgreSqlColumnDefinitions();
        for (java.util.Map.Entry<String, java.util.Map<String, Migrations.PostgreSqlColumnDefinition>> table
                : expectedColumns.entrySet()) {
            java.util.Map<String, ActualColumn> actualColumns = actual.getOrDefault(table.getKey(), java.util.Map.of());
            for (java.util.Map.Entry<String, Migrations.PostgreSqlColumnDefinition> expected : table.getValue().entrySet()) {
                ActualColumn found = actualColumns.get(expected.getKey());
                Migrations.PostgreSqlColumnDefinition definition = expected.getValue();
                if (found == null || !definition.type().equals(found.type())
                        || definition.notNull() != found.notNull()
                        || definition.identity() != found.identity()) {
                    throw new SQLException("PostgreSQL column definition mismatch for " + table.getKey() + "."
                            + expected.getKey() + ": expected " + definition + " but found " + found + ".");
                }
                if (definition.identity()) {
                    if (!"BY DEFAULT".equalsIgnoreCase(found.identityGeneration())) {
                        throw new SQLException("PostgreSQL identity generation mode mismatch for "
                                + table.getKey() + "." + expected.getKey() + ": expected BY DEFAULT but found "
                                + found.identityGeneration() + ".");
                    }
                } else if (!normalizeColumnDefault(definition.defaultExpression(), definition.type())
                        .equals(normalizeColumnDefault(found.defaultExpression(), definition.type()))) {
                    throw new SQLException("PostgreSQL column default mismatch for " + table.getKey() + "."
                            + expected.getKey() + ": expected " + definition.defaultExpression()
                            + " but found " + found.defaultExpression() + ".");
                }
            }
        }
        java.util.Set<String> pluginTables = expectedColumns.keySet();
        for (java.util.Map.Entry<String, java.util.Map<String, ActualColumn>> table : actual.entrySet()) {
            if (!pluginTables.contains(table.getKey())) continue;
            java.util.Set<String> expectedNames = expectedColumns.get(table.getKey()).keySet();
            for (String actualName : table.getValue().keySet()) {
                if (!expectedNames.contains(actualName)) {
                    throw new SQLException("PostgreSQL contains an unexpected column on plugin table: "
                            + table.getKey() + "." + actualName + ".");
                }
            }
        }
    }

    private static String normalizeColumnDefault(String expression, String type) {
        if (expression == null) return "";
        String normalized = expression.trim();
        normalized = normalized.replaceAll("::(?:text|bigint|integer|smallint|numeric|boolean|double precision)(?:\\[\\])?", "");
        if (!"text".equals(type)) {
            java.util.regex.Matcher quotedNumber = java.util.regex.Pattern.compile("'(-?\\d+(?:\\.\\d+)?)'").matcher(normalized);
            if (quotedNumber.matches()) normalized = quotedNumber.group(1);
        }
        normalized = normalizeSqlFragment(normalized);
        while (hasSingleOuterParenthesisPair(normalized)) {
            normalized = normalized.substring(1, normalized.length() - 1).trim();
        }
        return normalized;
    }


    private void verifyRequiredKeyConstraints(Connection connection) throws SQLException {
        java.util.Map<String, java.util.Map<Integer, String>> columns = new java.util.HashMap<>();
        java.util.Map<String, String[]> metadata = new java.util.HashMap<>();
        String query = "SELECT c.relname,con.conname,con.contype,a.attname,k.ordinality "
                + "FROM pg_constraint con JOIN pg_class c ON c.oid=con.conrelid "
                + "JOIN pg_namespace n ON n.oid=c.relnamespace "
                + "CROSS JOIN LATERAL unnest(con.conkey) WITH ORDINALITY AS k(attnum,ordinality) "
                + "JOIN pg_attribute a ON a.attrelid=c.oid AND a.attnum=k.attnum "
                + "WHERE n.nspname=current_schema() AND con.contype IN ('p','u') "
                + "ORDER BY c.relname,con.conname,k.ordinality";
        try (Statement statement = connection.createStatement(); java.sql.ResultSet rs = statement.executeQuery(query)) {
            while (rs.next()) {
                String table = rs.getString(1).toLowerCase(java.util.Locale.ROOT);
                String name = rs.getString(2).toLowerCase(java.util.Locale.ROOT);
                String kind = rs.getString(3);
                String key = table + "." + name;
                metadata.put(key, new String[]{table, kind});
                columns.computeIfAbsent(key, ignored -> new java.util.TreeMap<>())
                        .put(rs.getInt(5), rs.getString(4).toLowerCase(java.util.Locale.ROOT));
            }
        }
        java.util.Set<Migrations.KeyConstraint> actual = new java.util.HashSet<>();
        for (java.util.Map.Entry<String, java.util.Map<Integer, String>> entry : columns.entrySet()) {
            String[] details = metadata.get(entry.getKey());
            actual.add(new Migrations.KeyConstraint(details[0], details[1],
                    java.util.List.copyOf(entry.getValue().values())));
        }
        java.util.Set<Migrations.KeyConstraint> expectedConstraints =
                new java.util.HashSet<>(Migrations.expectedKeyConstraints());
        for (Migrations.KeyConstraint expected : expectedConstraints) {
            if (!actual.contains(expected)) {
                throw new SQLException("PostgreSQL is missing required "
                        + ("p".equals(expected.kind()) ? "PRIMARY KEY " : "UNIQUE constraint ")
                        + expected.table() + expected.columns() + ".");
            }
        }
        java.util.Set<String> pluginTables = Migrations.expectedPostgreSqlColumnDefinitions().keySet();
        for (Migrations.KeyConstraint found : actual) {
            if (pluginTables.contains(found.table()) && !expectedConstraints.contains(found)) {
                throw new SQLException("PostgreSQL contains an unexpected primary/unique constraint on plugin table "
                        + found.table() + found.columns() + ".");
            }
        }
    }

    private void verifyRequiredCheckConstraints(Connection connection) throws SQLException {
        record ActualCheck(java.util.List<String> columns, String definition) {}
        java.util.Map<String, ActualCheck> actual = new java.util.HashMap<>();
        String query = "SELECT c.relname,con.conname,"
                + "COALESCE(string_agg(a.attname::text, ',' ORDER BY k.ordinality),''),"
                + "pg_get_constraintdef(con.oid) "
                + "FROM pg_constraint con "
                + "JOIN pg_class c ON c.oid=con.conrelid JOIN pg_namespace n ON n.oid=c.relnamespace "
                + "LEFT JOIN LATERAL unnest(con.conkey) WITH ORDINALITY AS k(attnum,ordinality) ON TRUE "
                + "LEFT JOIN pg_attribute a ON a.attrelid=c.oid AND a.attnum=k.attnum "
                + "WHERE n.nspname=current_schema() AND con.contype='c' "
                + "GROUP BY c.relname,con.conname,con.oid";
        try (Statement statement = connection.createStatement(); java.sql.ResultSet rs = statement.executeQuery(query)) {
            while (rs.next()) {
                String table = rs.getString(1).toLowerCase(java.util.Locale.ROOT);
                String name = rs.getString(2).toLowerCase(java.util.Locale.ROOT);
                String columnList = rs.getString(3);
                java.util.List<String> columns = columnList == null || columnList.isBlank() ? java.util.List.of()
                        : java.util.Arrays.stream(columnList.split(","))
                                .map(value -> value.toLowerCase(java.util.Locale.ROOT)).toList();
                actual.put(table + "." + name, new ActualCheck(columns, rs.getString(4)));
            }
        }
        java.util.Set<String> expectedKeys = new java.util.HashSet<>();
        for (Migrations.CheckConstraint expected : Migrations.expectedCheckConstraints()) {
            String key = expected.table() + "." + expected.name();
            expectedKeys.add(key);
            ActualCheck found = actual.get(key);
            if (found == null || !expected.columns().equals(found.columns())) {
                throw new SQLException("PostgreSQL CHECK constraint is missing or references different columns: "
                        + key + " (expected " + expected.columns() + ", found "
                        + (found == null ? null : found.columns()) + ").");
            }
            String expectedExpression = normalizeCheckExpression(
                    PostgreSqlMigrationDialect.translateCheckExpression(expected.expression()));
            String actualExpression = normalizeCheckExpression(found.definition());
            if (!expectedExpression.equals(actualExpression)) {
                throw new SQLException("PostgreSQL CHECK constraint expression differs from migration DDL for "
                        + key + ": expected " + expectedExpression + " but found " + actualExpression + ".");
            }
        }
        java.util.Set<String> pluginTables = Migrations.expectedPostgreSqlColumnDefinitions().keySet();
        for (String key : actual.keySet()) {
            String table = key.substring(0, key.indexOf('.'));
            if (pluginTables.contains(table) && !expectedKeys.contains(key)) {
                throw new SQLException("PostgreSQL contains an unexpected CHECK constraint on plugin table: " + key);
            }
        }
    }

    private static String normalizeCheckExpression(String definition) {
        if (definition == null) return "";
        String expression = definition.trim();
        java.util.regex.Matcher check = java.util.regex.Pattern.compile("(?is)^CHECK\\s*\\((.*)\\)$").matcher(expression);
        if (check.matches()) expression = check.group(1);
        expression = expression.replaceAll("(?i)::(?:text|bigint|integer|smallint|numeric|boolean|double precision)(?:\\[\\])?", "");
        expression = expression.replaceAll("(?i)=\\s*ANY\\s*\\(\\s*ARRAY\\s*\\[", " IN (");
        expression = expression.replaceAll("\\]\\s*\\)", ")");
        return normalizeIndexPredicate(expression);
    }


    private void verifyNoUnexpectedUniqueIndexes(Connection connection) throws SQLException {
        java.util.Set<String> pluginTables = Migrations.expectedPostgreSqlColumnDefinitions().keySet();
        java.util.Map<String, String> expectedUnique = Migrations.expectedUniqueIndexTables();
        String query = "SELECT t.relname,i.relname FROM pg_index x "
                + "JOIN pg_class i ON i.oid=x.indexrelid JOIN pg_class t ON t.oid=x.indrelid "
                + "JOIN pg_namespace n ON n.oid=t.relnamespace "
                + "WHERE n.nspname=current_schema() AND x.indisunique AND NOT x.indisprimary "
                + "AND NOT EXISTS(SELECT 1 FROM pg_constraint con WHERE con.conindid=x.indexrelid)";
        try (Statement statement = connection.createStatement(); java.sql.ResultSet rs = statement.executeQuery(query)) {
            while (rs.next()) {
                String table = rs.getString(1).toLowerCase(java.util.Locale.ROOT);
                String index = rs.getString(2).toLowerCase(java.util.Locale.ROOT);
                if (pluginTables.contains(table) && !table.equals(expectedUnique.get(index))) {
                    throw new SQLException("PostgreSQL contains an unexpected unique index on plugin table: "
                            + table + "." + index + ".");
                }
            }
        }
    }

    private static boolean isBytewiseLocale(String locale) {
        if (locale == null) return false;
        String normalized = locale.trim().toUpperCase(java.util.Locale.ROOT).replace('_', '-');
        return normalized.equals("C") || normalized.equals("POSIX")
                || normalized.equals("C.UTF-8") || normalized.equals("C.UTF8");
    }

    private void verifyPostgreSqlTextSemantics(Connection connection) throws SQLException {
        String databaseSettings = "SELECT current_setting('server_encoding'),d.datcollate,d.datctype "
                + "FROM pg_database d WHERE d.datname=current_database()";
        try (Statement statement = connection.createStatement();
             java.sql.ResultSet rs = statement.executeQuery(databaseSettings)) {
            if (!rs.next()) throw new SQLException("Could not read PostgreSQL database text settings.");
            if (!"UTF8".equalsIgnoreCase(rs.getString(1))
                    || !isBytewiseLocale(rs.getString(2)) || !isBytewiseLocale(rs.getString(3))) {
                throw new SQLException("PostgreSQL requires UTF8 encoding and bytewise C/POSIX locale semantics; "
                        + "found encoding=" + rs.getString(1) + ", LC_COLLATE=" + rs.getString(2)
                        + ", LC_CTYPE=" + rs.getString(3) + ".");
            }
        }
        String columnCollation = "SELECT c.relname,a.attname,co.collname,co.collcollate,co.collctype "
                + "FROM pg_attribute a JOIN pg_class c ON c.oid=a.attrelid "
                + "JOIN pg_namespace n ON n.oid=c.relnamespace "
                + "JOIN pg_collation co ON co.oid=a.attcollation "
                + "WHERE n.nspname=current_schema() AND a.attnum>0 AND NOT a.attisdropped "
                + "AND (NOT co.collisdeterministic OR (co.collprovider<>'d' AND ("
                + "UPPER(REPLACE(COALESCE(co.collcollate,''),'_','-')) NOT IN ('C','POSIX','C.UTF-8','C.UTF8') "
                + "OR UPPER(REPLACE(COALESCE(co.collctype,''),'_','-')) NOT IN ('C','POSIX','C.UTF-8','C.UTF8'))))";
        java.util.Set<String> pluginTables = Migrations.expectedPostgreSqlColumnDefinitions().keySet();
        try (Statement statement = connection.createStatement();
             java.sql.ResultSet rs = statement.executeQuery(columnCollation)) {
            while (rs.next()) {
                String table = rs.getString(1).toLowerCase(java.util.Locale.ROOT);
                if (!pluginTables.contains(table)) continue;
                throw new SQLException("PostgreSQL column " + table + "." + rs.getString(2)
                        + " uses non-bytewise collation " + rs.getString(3) + " ("
                        + rs.getString(4) + "/" + rs.getString(5)
                        + "); SQLite-compatible bytewise text semantics are required.");
            }
        }
    }

    private void verifyPostgreSqlPermanentTables(Connection connection) throws SQLException {
        java.util.Set<String> pluginTables = Migrations.expectedPostgreSqlColumnDefinitions().keySet();
        String query = "SELECT c.relname,c.relkind,c.relpersistence FROM pg_class c "
                + "JOIN pg_namespace n ON n.oid=c.relnamespace WHERE n.nspname=current_schema()";
        try (Statement statement = connection.createStatement(); java.sql.ResultSet rs = statement.executeQuery(query)) {
            while (rs.next()) {
                String table = rs.getString(1).toLowerCase(java.util.Locale.ROOT);
                if (!pluginTables.contains(table)) continue;
                String kind = rs.getString(2);
                String persistence = rs.getString(3);
                if (!"r".equals(kind) || !"p".equals(persistence)) {
                    throw new SQLException("PostgreSQL plugin table " + table
                            + " must be a permanent logged ordinary table (relkind=r, relpersistence=p); found "
                            + kind + "/" + persistence + ".");
                }
            }
        }
    }

    private void verifyPostgreSqlConstraints(Connection connection) throws SQLException {
        verifyPostgreSqlPermanentTables(connection);
        verifyNoUnexpectedUniqueIndexes(connection);
        String invalidIndex = "SELECT i.relname FROM pg_index x "
                + "JOIN pg_class i ON i.oid=x.indexrelid "
                + "JOIN pg_class t ON t.oid=x.indrelid "
                + "JOIN pg_namespace n ON n.oid=t.relnamespace "
                + "WHERE n.nspname=current_schema() AND (NOT x.indisvalid OR NOT x.indisready OR NOT x.indislive) LIMIT 1";
        try (Statement statement = connection.createStatement();
             java.sql.ResultSet rs = statement.executeQuery(invalidIndex)) {
            if (rs.next()) throw new SQLException("PostgreSQL contains an invalid or not-ready index: " + rs.getString(1));
        }
        verifyPostgreSqlTextSemantics(connection);
        String sql = "SELECT conname FROM pg_constraint "
                + "WHERE connamespace = current_schema()::regnamespace "
                + "AND NOT convalidated LIMIT 1";
        try (Statement statement = connection.createStatement();
             java.sql.ResultSet rs = statement.executeQuery(sql)) {
            if (rs.next()) {
                throw new SQLException("PostgreSQL contains an unvalidated constraint: " + rs.getString(1));
            }
        }
        String deferrableConstraint = "SELECT conname FROM pg_constraint "
                + "WHERE connamespace=current_schema()::regnamespace AND (condeferrable OR condeferred) LIMIT 1";
        try (Statement statement = connection.createStatement();
             java.sql.ResultSet rs = statement.executeQuery(deferrableConstraint)) {
            if (rs.next()) {
                throw new SQLException("PostgreSQL constraint " + rs.getString(1)
                        + " is deferrable; Source Economy requires immediate integrity enforcement.");
            }
        }
        String rowLevelSecurity = "SELECT c.relname FROM pg_class c "
                + "JOIN pg_namespace n ON n.oid=c.relnamespace "
                + "WHERE n.nspname=current_schema() AND c.relkind IN ('r','p') "
                + "AND (c.relrowsecurity OR c.relforcerowsecurity) LIMIT 1";
        try (Statement statement = connection.createStatement();
             java.sql.ResultSet rs = statement.executeQuery(rowLevelSecurity)) {
            if (rs.next()) {
                throw new SQLException("PostgreSQL table " + rs.getString(1)
                        + " has row-level security enabled; economy writes must not be filtered by external policies.");
            }
        }
        String disabledTrigger = "SELECT t.tgname FROM pg_trigger t "
                + "JOIN pg_class c ON c.oid=t.tgrelid "
                + "JOIN pg_namespace n ON n.oid=c.relnamespace "
                + "WHERE n.nspname=current_schema() AND NOT t.tgisinternal "
                + "AND t.tgenabled NOT IN ('O','A') LIMIT 1";
        try (Statement statement = connection.createStatement();
             java.sql.ResultSet rs = statement.executeQuery(disabledTrigger)) {
            if (rs.next()) {
                throw new SQLException("PostgreSQL has an economy trigger that is not enabled for normal writes: "
                        + rs.getString(1));
            }
        }
        java.util.Map<String, String[]> actualTriggers = new java.util.HashMap<>();
        String triggerInventory = "SELECT t.tgname,c.relname,p.proname,pg_get_triggerdef(t.oid),pg_get_functiondef(p.oid),"
                + "l.lanname,p.prosecdef::text,p.provolatile::text,p.pronargs::text,p.prorettype::regtype::text,"
                + "COALESCE(array_to_string(p.proconfig,','),'') "
                + "FROM pg_trigger t "
                + "JOIN pg_class c ON c.oid=t.tgrelid "
                + "JOIN pg_namespace n ON n.oid=c.relnamespace "
                + "JOIN pg_proc p ON p.oid=t.tgfoid AND p.pronamespace=n.oid "
                + "JOIN pg_language l ON l.oid=p.prolang "
                + "WHERE n.nspname=current_schema() AND NOT t.tgisinternal";
        try (Statement statement = connection.createStatement();
             java.sql.ResultSet rs = statement.executeQuery(triggerInventory)) {
            while (rs.next()) {
                String name = rs.getString(1);
                if (actualTriggers.putIfAbsent(name,
                        new String[]{rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5),
                                rs.getString(6), rs.getString(7), rs.getString(8), rs.getString(9),
                                rs.getString(10), rs.getString(11)}) != null) {
                    throw new SQLException("PostgreSQL contains duplicate user trigger names in the Source Economy schema: " + name);
                }
            }
        }
        java.util.Map<String, PostgreSqlMigrationDialect.TriggerDefinition> expectedDefinitions =
                Migrations.expectedTriggerDefinitions();
        java.util.Map<String, String> expectedBodies = Migrations.expectedTriggerFunctionBodies();
        if (!actualTriggers.keySet().equals(expectedDefinitions.keySet())) {
            java.util.Set<String> unexpected = new java.util.HashSet<>(actualTriggers.keySet());
            unexpected.removeAll(expectedDefinitions.keySet());
            java.util.Set<String> missing = new java.util.HashSet<>(expectedDefinitions.keySet());
            missing.removeAll(actualTriggers.keySet());
            throw new SQLException("PostgreSQL trigger inventory differs from Source Economy migrations; unexpected="
                    + unexpected + ", missing=" + missing + ".");
        }
        for (java.util.Map.Entry<String, PostgreSqlMigrationDialect.TriggerDefinition> expected
                : expectedDefinitions.entrySet()) {
            String[] actual = actualTriggers.get(expected.getKey());
            String expectedFunction = "source_economy_fn_" + expected.getKey();
            PostgreSqlMigrationDialect.TriggerDefinition definition = expected.getValue();
            String signature = (" " + definition.timing() + " " + definition.event()
                    + " ON " + definition.table() + " FOR EACH ROW ").toUpperCase(java.util.Locale.ROOT);
            String actualDefinition = actual == null || actual[2] == null ? ""
                    : actual[2].toUpperCase(java.util.Locale.ROOT);
            String actualBody = actual == null || actual[3] == null ? ""
                    : normalizeSqlFragment(extractPostgreSqlFunctionBody(actual[3]));
            String expectedBody = normalizeSqlFragment(expectedBodies.get(expected.getKey()));
            if (actual == null || !definition.table().equals(actual[0])
                    || !expectedFunction.equals(actual[1]) || !actualDefinition.contains(signature)
                    || !"plpgsql".equals(actual[4]) || !"false".equals(actual[5])
                    || !"v".equals(actual[6]) || !"0".equals(actual[7])
                    || !"trigger".equals(actual[8]) || !actual[9].isEmpty()
                    || expectedBody == null || !expectedBody.equals(actualBody)) {
                throw new SQLException("PostgreSQL integrity trigger/function is missing or differs from its "
                        + "catalog definition (table, event, UPDATE OF columns, row scope or rule body): "
                        + expected.getKey());
            }
        }
    }

    private static String extractPostgreSqlFunctionBody(String definition) throws SQLException {
        java.util.regex.Matcher matcher = java.util.regex.Pattern.compile(
                "(?is)\\bAS\\s+\\$([A-Za-z_0-9]*)\\$(.*?)\\$\\1\\$\\s*;?\\s*$").matcher(definition);
        if (!matcher.find()) throw new SQLException("Could not inspect PostgreSQL integrity trigger function body.");
        return matcher.group(2).trim();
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
