package com.minesource.economy.core;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HexFormat;
import java.util.List;

/**
 * Durable per-statement journal for MySQL-family DDL migrations.
 *
 * <p>MySQL and MariaDB may implicitly commit DDL. This journal therefore
 * commits its state transitions independently of the DDL statement. Startup
 * uses it only after the complete migration plans and object inspectors have
 * passed their fail-closed preflight.</p>
 */
final class MySqlMigrationJournal {
    private static final String TABLE = "source_economy_migration_journal";

    enum ObjectState {
        PRESENT,
        ABSENT,
        UNKNOWN
    }

    enum RecoveryPolicy {
        /** DDL whose postcondition can be inspected exactly in information_schema. */
        INSPECT_OBJECT,
        /** Deterministic DML that is safe to execute again after an uncertain outcome. */
        RETRY_IDEMPOTENT,
        /** No automatic recovery is safe. */
        MANUAL_ONLY
    }

    record PlannedStatement(String key, String sql, RecoveryPolicy recoveryPolicy) {
        PlannedStatement {
            if (key == null || !key.matches("[A-Za-z0-9_.:-]{1,128}")) {
                throw new IllegalArgumentException("Invalid migration statement key.");
            }
            if (sql == null || sql.isBlank() || sql.indexOf('\0') >= 0) {
                throw new IllegalArgumentException("Migration SQL must be a non-empty statement.");
            }
            if (recoveryPolicy == null) throw new IllegalArgumentException("Recovery policy is required.");
        }
    }

    @FunctionalInterface
    interface Inspector {
        ObjectState inspect(Connection connection, PlannedStatement statement) throws SQLException;
    }

    @FunctionalInterface
    interface Executor {
        void execute(Connection connection, PlannedStatement statement) throws SQLException;
    }

    private MySqlMigrationJournal() {}

    private static String requiredBinaryNoPadCollation(Connection connection) throws SQLException {
        String product = connection.getMetaData().getDatabaseProductName();
        if (product != null && product.toLowerCase(java.util.Locale.ROOT).contains("mariadb")) {
            // MariaDB 10.x exposes NO PAD collations by name; PAD_ATTRIBUTE was only
            // added to INFORMATION_SCHEMA.COLLATIONS in MariaDB 12.1.
            String collation = null;
            try (PreparedStatement query = connection.prepareStatement(
                    "SELECT collation_name FROM information_schema.collations "
                            + "WHERE character_set_name='utf8mb4' AND LOWER(collation_name)='utf8mb4_nopad_bin'");
                 ResultSet rs = query.executeQuery()) {
                if (rs.next()) collation = rs.getString(1);
            }
            if (collation == null || !collation.matches("[A-Za-z0-9_]{1,64}")) {
                throw new SQLException("MariaDB requires utf8mb4_nopad_bin for migration metadata; "
                        + "refusing to create journal tables.");
            }
            try (Statement statement = connection.createStatement();
                 ResultSet rs = statement.executeQuery("SELECT "
                         + "(_utf8mb4'a ' COLLATE " + collation + ") = "
                         + "(_utf8mb4'a' COLLATE " + collation + ")")) {
                if (!rs.next() || rs.getInt(1) != 0) {
                    throw new SQLException("MariaDB collation " + collation
                            + " does not preserve trailing spaces as NO PAD.");
                }
            }
            return collation;
        }

        String query = "SELECT collation_name FROM information_schema.collations "
                + "WHERE character_set_name='utf8mb4' AND RIGHT(LOWER(collation_name),4)='_bin' "
                + "AND UPPER(pad_attribute)='NO PAD' "
                + "ORDER BY CASE WHEN collation_name='utf8mb4_0900_bin' THEN 0 "
                + "WHEN collation_name='utf8mb4_nopad_bin' THEN 1 ELSE 2 END LIMIT 1";
        try (Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery(query)) {
            if (!rs.next()) {
                throw new SQLException("MySQL requires an available utf8mb4 binary NO PAD collation "
                        + "for migration metadata; refusing to create journal tables.");
            }
            String collation = rs.getString(1);
            if (collation == null || !collation.matches("[A-Za-z0-9_]{1,64}")) {
                throw new SQLException("Server returned an invalid utf8mb4 binary NO PAD collation name.");
            }
            if (rs.next()) throw new SQLException("Server returned an ambiguous binary NO PAD collation selection.");
            return collation;
        }
    }

    static void ensureMetaTable(Connection connection) throws SQLException {
        if (connection == null || connection.isClosed()) {
            throw new SQLException("A live connection is required to create MySQL/MariaDB metadata.");
        }
        if (!connection.getAutoCommit()) {
            throw new SQLException("MySQL/MariaDB metadata DDL requires auto-commit mode.");
        }
        String collation = requiredBinaryNoPadCollation(connection);
        try (Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE IF NOT EXISTS meta ("
                    + "`key` VARCHAR(191) NOT NULL PRIMARY KEY,"
                    + "value LONGTEXT NULL"
                    + ") ENGINE=InnoDB ROW_FORMAT=DYNAMIC DEFAULT CHARSET=utf8mb4 COLLATE=" + collation);
        }
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT ENGINE FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='meta'");
             ResultSet rs = query.executeQuery()) {
            if (!rs.next() || !"InnoDB".equalsIgnoreCase(rs.getString(1))) {
                throw new SQLException("MySQL/MariaDB migration metadata table must use InnoDB.");
            }
        }
        verifyColumns(connection, "meta", java.util.Map.of("key", "varchar:191", "value", "longtext"));
        verifyInnoDbDynamicTable(connection, "meta");
        verifyTextCollation(connection, "meta", collation);
        verifyIndex(connection, "meta", "PRIMARY", List.of("key"), true);
        verifyNoUnexpectedIndexes(connection, "meta", List.of("PRIMARY"));
    }

    static int readSchemaVersion(Connection connection) throws SQLException {
        String value = null;
        boolean found = false;
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT value FROM meta WHERE `key`='schema_version'");
             ResultSet rs = query.executeQuery()) {
            if (rs.next()) {
                found = true;
                value = rs.getString(1);
            }
        }
        if (!found) return 0;
        if (value == null) {
            throw new SQLException("MySQL/MariaDB schema_version exists but is NULL; refusing to modify the database.");
        }
        try {
            int version = Integer.parseInt(value);
            if (version < 0 || !Integer.toString(version).equals(value)) {
                throw new NumberFormatException("non-canonical or negative version");
            }
            return version;
        } catch (NumberFormatException invalid) {
            throw new SQLException("Invalid MySQL/MariaDB schema_version; refusing to modify the database.", invalid);
        }
    }

    static void advanceSchemaVersion(Connection connection, int expectedCurrent, int nextVersion)
            throws SQLException {
        if (expectedCurrent < 0 || nextVersion != expectedCurrent + 1) {
            throw new IllegalArgumentException("Schema versions must advance exactly one step.");
        }
        if (connection == null || connection.isClosed() || !connection.getAutoCommit()) {
            throw new SQLException("Schema version advancement requires a live auto-commit connection.");
        }
        int current = readSchemaVersion(connection);
        if (current == nextVersion) return;
        if (current != expectedCurrent) {
            throw new SQLException("Schema version changed unexpectedly from " + expectedCurrent + " to "
                    + current + "; refusing a non-monotonic migration update.");
        }
        if (current == 0) {
            try (PreparedStatement update = connection.prepareStatement(
                    "UPDATE meta SET value=? WHERE `key`='schema_version' AND value='0'")) {
                update.setString(1, Integer.toString(nextVersion));
                if (update.executeUpdate() == 1) return;
            }
            try (PreparedStatement insert = connection.prepareStatement(
                    "INSERT INTO meta(`key`,value) VALUES('schema_version',?)")) {
                insert.setString(1, Integer.toString(nextVersion));
                if (insert.executeUpdate() != 1) {
                    throw new SQLException("Could not persist schema version " + nextVersion + ".");
                }
            }
            return;
        }
        try (PreparedStatement update = connection.prepareStatement(
                "UPDATE meta SET value=? WHERE `key`='schema_version' AND value=?")) {
            update.setString(1, Integer.toString(nextVersion));
            update.setString(2, Integer.toString(expectedCurrent));
            if (update.executeUpdate() != 1) {
                throw new SQLException("Schema version compare-and-set failed while advancing to " + nextVersion + ".");
            }
        }
    }

    static void validateCatalogBounds(Connection connection, int supportedVersion) throws SQLException {
        int schemaVersion = readSchemaVersion(connection);
        if (supportedVersion < schemaVersion || supportedVersion > Migrations.currentVersion()) {
            throw new SQLException("Migration journal validation received an invalid supported version.");
        }
        java.util.Map<Integer, List<PlannedStatement>> plans = new java.util.HashMap<>();
        java.util.Map<Integer, Integer> rowCounts = new java.util.HashMap<>();
        String query = "SELECT migration_id,statement_no,statement_key,statement_hash,state,"
                + "started_at,completed_at,attempts,last_error_code,last_error_message FROM " + TABLE
                + " ORDER BY migration_id,statement_no";
        try (PreparedStatement statement = connection.prepareStatement(query);
             ResultSet rs = statement.executeQuery()) {
            while (rs.next()) {
                int migrationId = rs.getInt(1);
                int statementNo = rs.getInt(2);
                if (migrationId < 1 || migrationId > supportedVersion || statementNo < 0) {
                    throw new SQLException("Migration journal contains an unsupported future/invalid version "
                            + migrationId + ", statement " + statementNo + ".");
                }
                List<PlannedStatement> plan = plans.get(migrationId);
                if (plan == null) {
                    plan = Migrations.mySqlMigrationPlan(migrationId);
                    plans.put(migrationId, plan);
                }
                if (statementNo >= plan.size()) {
                    throw new SQLException("Migration journal contains an out-of-range statement "
                            + migrationId + ":" + statementNo + ".");
                }
                PlannedStatement expected = plan.get(statementNo);
                if (!expected.key().equals(rs.getString(3))
                        || !sha256(expected.sql()).equalsIgnoreCase(rs.getString(4))) {
                    throw new SQLException("Migration journal fingerprint differs from the source catalog for "
                            + migrationId + ":" + statementNo + ".");
                }
                String state = rs.getString(5);
                long startedAt = rs.getLong(6);
                long completedAt = rs.getLong(7);
                int attempts = rs.getInt(8);
                String lastErrorCode = rs.getString(9);
                String lastErrorMessage = rs.getString(10);
                if (!"PENDING".equals(state) && !"RUNNING".equals(state) && !"APPLIED".equals(state)) {
                    throw new SQLException("Migration journal contains an unknown state for "
                            + migrationId + ":" + statementNo + ".");
                }
                if (startedAt < 0 || completedAt < 0 || attempts < 0
                        || "PENDING".equals(state) && (startedAt != 0 || completedAt != 0 || attempts != 0)
                        || "RUNNING".equals(state) && (startedAt == 0 || completedAt != 0 || attempts == 0)
                        || "APPLIED".equals(state) && (startedAt == 0 || completedAt == 0 || attempts == 0
                                || lastErrorCode == null || !lastErrorCode.isEmpty()
                                || lastErrorMessage == null || !lastErrorMessage.isEmpty())) {
                    throw new SQLException("Migration journal timestamps, attempts or error fields are inconsistent for "
                            + migrationId + ":" + statementNo + ".");
                }
                if (migrationId <= schemaVersion && !"APPLIED".equals(state)) {
                    throw new SQLException("Migration journal version " + migrationId
                            + " is marked in schema_version but statement " + statementNo + " is not APPLIED.");
                }
                rowCounts.merge(migrationId, 1, Integer::sum);
            }
        }
        for (int version = 1; version <= schemaVersion; version++) {
            List<PlannedStatement> plan = plans.get(version);
            if (plan == null) {
                plan = Migrations.mySqlMigrationPlan(version);
                plans.put(version, plan);
            }
            int actual = rowCounts.getOrDefault(version, 0);
            if (actual != plan.size()) {
                throw new SQLException("Migration journal history for version " + version
                        + " is incomplete: expected " + plan.size() + " statements but found " + actual + ".");
            }
        }
    }

    static void validateAppliedObjects(Connection connection, int schemaVersion,
                                       List<List<PlannedStatement>> plans, Inspector inspector)
            throws SQLException {
        if (schemaVersion < 0 || schemaVersion > plans.size() || inspector == null) {
            throw new SQLException("Invalid applied-object validation request.");
        }
        java.util.Map<String, PlannedStatement> latestTriggerActions = new java.util.HashMap<>();
        for (int version = 1; version <= schemaVersion; version++) {
            for (PlannedStatement statement : plans.get(version - 1)) {
                String trigger = triggerName(statement.sql());
                if (trigger != null) latestTriggerActions.put(trigger, statement);
            }
        }
        java.util.Set<String> expectedActiveTriggers = new java.util.HashSet<>();
        for (java.util.Map.Entry<String, PlannedStatement> entry : latestTriggerActions.entrySet()) {
            if (entry.getValue().sql().stripLeading().regionMatches(true, 0, "CREATE TRIGGER", 0,
                    "CREATE TRIGGER".length())) {
                expectedActiveTriggers.add(entry.getKey());
            }
        }
        java.util.Set<String> actualTriggers = new java.util.HashSet<>();
        try (Statement query = connection.createStatement();
             ResultSet rs = query.executeQuery(
                     "SELECT trigger_name FROM information_schema.triggers WHERE trigger_schema=DATABASE()")) {
            while (rs.next()) {
                String name = rs.getString(1);
                if (name != null) actualTriggers.add(name.toLowerCase(java.util.Locale.ROOT));
            }
        }
        if (!actualTriggers.equals(expectedActiveTriggers)) {
            java.util.Set<String> unexpected = new java.util.HashSet<>(actualTriggers);
            unexpected.removeAll(expectedActiveTriggers);
            java.util.Set<String> missing = new java.util.HashSet<>(expectedActiveTriggers);
            missing.removeAll(actualTriggers);
            throw new SQLException("MySQL/MariaDB trigger catalog differs from the applied migration history; "
                    + "unexpected=" + unexpected + ", missing=" + missing + ".");
        }
        for (int version = 1; version <= schemaVersion; version++) {
            List<PlannedStatement> plan = plans.get(version - 1);
            for (PlannedStatement statement : plan) {
                if (statement.recoveryPolicy() != RecoveryPolicy.INSPECT_OBJECT) continue;
                String trigger = triggerName(statement.sql());
                if (trigger != null && latestTriggerActions.get(trigger) != statement) continue;
                ObjectState state = inspector.inspect(connection, statement);
                if (state != ObjectState.PRESENT) {
                    throw new SQLException("Previously applied MySQL/MariaDB migration object is missing or differs "
                            + "from the catalog at version " + version + ", statement " + statement.key() + ".");
                }
            }
        }
    }

    private static String triggerName(String sql) {
        java.util.regex.Matcher create = java.util.regex.Pattern.compile(
                "(?is)^\\s*CREATE\\s+TRIGGER\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?([A-Za-z_][A-Za-z0-9_]*)\\b")
                .matcher(sql);
        if (create.find()) return create.group(1).toLowerCase(java.util.Locale.ROOT);
        java.util.regex.Matcher drop = java.util.regex.Pattern.compile(
                "(?is)^\\s*DROP\\s+TRIGGER\\s+(?:IF\\s+EXISTS\\s+)?([A-Za-z_][A-Za-z0-9_]*)\\b")
                .matcher(sql);
        return drop.find() ? drop.group(1).toLowerCase(java.util.Locale.ROOT) : null;
    }

    /**
     * Executes one migration version in order. The caller must already hold
     * MySqlMigrationLock on this exact physical connection.
     */
    static void executeVersion(Connection connection, int migrationVersion,
                               List<PlannedStatement> statements,
                               Inspector inspector, Executor executor) throws SQLException {
        if (connection == null || connection.isClosed()) {
            throw new SQLException("A live connection is required for the migration journal.");
        }
        if (migrationVersion < 1 || statements == null || statements.isEmpty()
                || inspector == null || executor == null) {
            throw new IllegalArgumentException("Invalid migration journal execution arguments.");
        }
        int currentSchemaVersion = readSchemaVersion(connection);
        if (currentSchemaVersion != migrationVersion - 1) {
            throw new SQLException("Migration journal may execute only the next schema version: expected "
                    + (currentSchemaVersion + 1) + " but received " + migrationVersion + ".");
        }
        ensureJournal(connection);
        validateCatalogBounds(connection, migrationVersion);
        validateVersionRows(connection, migrationVersion, statements.size());
        for (int ordinal = 0; ordinal < statements.size(); ordinal++) {
            PlannedStatement planned = statements.get(ordinal);
            String hash = sha256(planned.sql());
            JournalRow row = readRow(connection, migrationVersion, ordinal);
            if (row != null && (!row.key().equals(planned.key()) || !row.hash().equals(hash))) {
                throw new SQLException("Migration journal fingerprint mismatch at version "
                        + migrationVersion + ", statement " + ordinal + "; refusing to rewrite history.");
            }
            if (row != null && "APPLIED".equals(row.state())) {
                ObjectState state = inspector.inspect(connection, planned);
                if (planned.recoveryPolicy() == RecoveryPolicy.INSPECT_OBJECT && state != ObjectState.PRESENT) {
                    throw new SQLException("Previously applied migration object is missing or unverifiable: "
                            + planned.key() + " (" + state + ").");
                }
                continue;
            }
            if (row != null && !"PENDING".equals(row.state()) && !"RUNNING".equals(row.state())) {
                throw new SQLException("Unknown migration journal state '" + row.state()
                        + "' for " + planned.key() + ".");
            }

            boolean recovering = row != null && "RUNNING".equals(row.state());
            if (recovering) {
                ObjectState state = inspector.inspect(connection, planned);
                if (state == ObjectState.PRESENT
                        && planned.recoveryPolicy() == RecoveryPolicy.INSPECT_OBJECT) {
                    markApplied(connection, migrationVersion, ordinal);
                    continue;
                }
                if (planned.recoveryPolicy() == RecoveryPolicy.MANUAL_ONLY
                        || (state == ObjectState.UNKNOWN
                        && planned.recoveryPolicy() != RecoveryPolicy.RETRY_IDEMPOTENT)) {
                    throw new SQLException("Migration statement has an ambiguous prior outcome and requires "
                            + "operator recovery: " + planned.key() + ".");
                }
            }

            if (row == null) insertPending(connection, migrationVersion, ordinal, planned.key(), hash);
            markRunning(connection, migrationVersion, ordinal);
            try {
                executor.execute(connection, planned);
                if (planned.recoveryPolicy() == RecoveryPolicy.INSPECT_OBJECT) {
                    ObjectState state = inspector.inspect(connection, planned);
                    if (state != ObjectState.PRESENT) {
                        throw new SQLException("DDL postcondition was not verified for " + planned.key()
                                + " (inspection=" + state + ").");
                    }
                }
                markApplied(connection, migrationVersion, ordinal);
            } catch (SQLException | RuntimeException | Error failure) {
                recordFailure(connection, migrationVersion, ordinal, failure);
                throw failure;
            }
        }
    }

    static void ensureJournal(Connection connection) throws SQLException {
        String collation = requiredBinaryNoPadCollation(connection);
        boolean previousAutoCommit = connection.getAutoCommit();
        if (!previousAutoCommit) {
            throw new SQLException("MySQL/MariaDB migration journal requires auto-commit mode between DDL statements.");
        }
        String ddl = "CREATE TABLE IF NOT EXISTS " + TABLE + " ("
                + "migration_id INT NOT NULL,"
                + "statement_no INT NOT NULL,"
                + "statement_key VARCHAR(128) NOT NULL,"
                + "statement_hash CHAR(64) NOT NULL,"
                + "state VARCHAR(16) NOT NULL,"
                + "started_at BIGINT NOT NULL DEFAULT 0,"
                + "completed_at BIGINT NOT NULL DEFAULT 0,"
                + "attempts INT NOT NULL DEFAULT 0,"
                + "last_error_code VARCHAR(64) NOT NULL DEFAULT '',"
                + "last_error_message VARCHAR(1000) NOT NULL DEFAULT '',"
                + "PRIMARY KEY (migration_id,statement_no),"
                + "UNIQUE KEY uq_source_economy_migration_statement_key (statement_key)"
                + ") ENGINE=InnoDB ROW_FORMAT=DYNAMIC DEFAULT CHARSET=utf8mb4 COLLATE=" + collation;
        try (Statement statement = connection.createStatement()) {
            statement.execute(ddl);
        }
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT ENGINE FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name=?")) {
            query.setString(1, TABLE);
            try (ResultSet rs = query.executeQuery()) {
                if (!rs.next() || !"InnoDB".equalsIgnoreCase(rs.getString(1))) {
                    throw new SQLException("Migration journal must exist as an InnoDB table.");
                }
            }
        }
        verifyColumns(connection, TABLE, java.util.Map.of(
                "migration_id", "int", "statement_no", "int", "statement_key", "varchar:128",
                "statement_hash", "char:64", "state", "varchar:16", "started_at", "bigint",
                "completed_at", "bigint", "attempts", "int", "last_error_code", "varchar:64",
                "last_error_message", "varchar:1000"));
        verifyInnoDbDynamicTable(connection, TABLE);
        verifyTextCollation(connection, TABLE, collation);
        verifyIndex(connection, TABLE, "PRIMARY", List.of("migration_id", "statement_no"), true);
        verifyIndex(connection, TABLE, "uq_source_economy_migration_statement_key",
                List.of("statement_key"), true);
        verifyNoUnexpectedIndexes(connection, TABLE,
                List.of("PRIMARY", "uq_source_economy_migration_statement_key"));
    }

    private static void validateVersionRows(Connection connection, int version, int statementCount)
            throws SQLException {
        int expectedOrdinal = 0;
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT statement_no FROM " + TABLE + " WHERE migration_id=? ORDER BY statement_no")) {
            query.setInt(1, version);
            try (ResultSet rs = query.executeQuery()) {
                while (rs.next()) {
                    int actual = rs.getInt(1);
                    if (actual != expectedOrdinal || actual >= statementCount) {
                        throw new SQLException("Migration journal has a missing or unexpected statement ordinal "
                                + actual + " for version " + version + ".");
                    }
                    expectedOrdinal++;
                }
            }
        }
    }

    private static void verifyInnoDbDynamicTable(Connection connection, String table) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT engine,row_format FROM information_schema.tables "
                        + "WHERE table_schema=DATABASE() AND table_name=?")) {
            query.setString(1, table);
            try (ResultSet rs = query.executeQuery()) {
                if (!rs.next() || !"InnoDB".equalsIgnoreCase(rs.getString(1))
                        || !"Dynamic".equalsIgnoreCase(rs.getString(2))) {
                    throw new SQLException("MySQL/MariaDB migration metadata table " + table
                            + " must use InnoDB ROW_FORMAT=DYNAMIC.");
                }
            }
        }
    }

    private static void verifyTextCollation(Connection connection, String table, String expected)
            throws SQLException {
        String query = "SELECT column_name,collation_name FROM information_schema.columns "
                + "WHERE table_schema=DATABASE() AND table_name=? AND collation_name IS NOT NULL";
        int checked = 0;
        try (PreparedStatement statement = connection.prepareStatement(query)) {
            statement.setString(1, table);
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    checked++;
                    if (!expected.equalsIgnoreCase(rs.getString(2))) {
                        throw new SQLException("MySQL/MariaDB " + table + "." + rs.getString(1)
                                + " uses collation " + rs.getString(2) + "; expected binary NO PAD "
                                + expected + ".");
                    }
                }
            }
        }
        if (checked == 0) throw new SQLException("MySQL/MariaDB " + table
                + " has no character columns to validate for binary NO PAD collation.");
    }

    private static void verifyColumns(Connection connection, String table,
                                       java.util.Map<String, String> expected) throws SQLException {
        java.util.Map<String, String> actual = new java.util.HashMap<>();
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT column_name,data_type,character_maximum_length,is_nullable FROM information_schema.columns "
                        + "WHERE table_schema=DATABASE() AND table_name=?")) {
            query.setString(1, table);
            try (ResultSet rs = query.executeQuery()) {
                while (rs.next()) {
                    String type = rs.getString(2).toLowerCase(java.util.Locale.ROOT);
                    if ("varchar".equals(type) || "char".equals(type)) {
                        long length = rs.getLong(3);
                        if (rs.wasNull()) {
                            throw new SQLException("MySQL/MariaDB metadata column " + table + "."
                                    + rs.getString(1) + " has no declared character length.");
                        }
                        type += ":" + length;
                    }
                    String columnName = rs.getString(1).toLowerCase(java.util.Locale.ROOT);
                    boolean nullableAllowed = "meta".equalsIgnoreCase(table) && "value".equals(columnName);
                    if (!"NO".equalsIgnoreCase(rs.getString(4)) && !nullableAllowed) {
                        throw new SQLException("MySQL/MariaDB " + table + "." + rs.getString(1)
                                + " must be NOT NULL for durable migration metadata.");
                    }
                    actual.put(rs.getString(1).toLowerCase(java.util.Locale.ROOT), type);
                }
            }
        }
        java.util.Map<String, String> normalizedExpected = new java.util.HashMap<>();
        expected.forEach((name, type) -> normalizedExpected.put(name.toLowerCase(java.util.Locale.ROOT), type));
        if (!actual.equals(normalizedExpected)) {
            throw new SQLException("MySQL/MariaDB " + table + " table columns differ from the required journal shape: "
                    + "expected " + normalizedExpected + " but found " + actual + ".");
        }
    }

    private static void verifyIndex(Connection connection, String table, String index,
                                    List<String> expectedColumns, boolean expectedUnique) throws SQLException {
        java.util.List<String> actualColumns = new java.util.ArrayList<>();
        Boolean unique = null;
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT column_name,non_unique,index_type,sub_part,collation FROM information_schema.statistics "
                        + "WHERE table_schema=DATABASE() AND table_name=? AND index_name=? "
                        + "ORDER BY seq_in_index")) {
            query.setString(1, table);
            query.setString(2, index);
            try (ResultSet rs = query.executeQuery()) {
                while (rs.next()) {
                    actualColumns.add(rs.getString(1).toLowerCase(java.util.Locale.ROOT));
                    if (!"BTREE".equalsIgnoreCase(rs.getString(3)) || rs.getObject(4) != null
                            || !"A".equalsIgnoreCase(rs.getString(5))) {
                        throw new SQLException("MySQL/MariaDB " + table + "." + index
                                + " must be a full-column ascending BTREE index.");
                    }
                    boolean currentUnique = rs.getInt(2) == 0;
                    if (unique != null && unique != currentUnique) {
                        throw new SQLException("Inconsistent uniqueness metadata for " + table + "." + index + ".");
                    }
                    unique = currentUnique;
                }
            }
        }
        if (!expectedColumns.equals(actualColumns) || unique == null || unique != expectedUnique) {
            throw new SQLException("MySQL/MariaDB " + table + " index " + index
                    + " differs from its required definition.");
        }
    }


    private static void verifyNoUnexpectedIndexes(Connection connection, String table, List<String> expectedNames) throws SQLException {
        java.util.Set<String> expected = expectedNames.stream().map(name -> name.toLowerCase(java.util.Locale.ROOT)).collect(java.util.stream.Collectors.toSet());
        java.util.Set<String> actual = new java.util.HashSet<>();
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT DISTINCT index_name FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name=?")) {
            query.setString(1, table);
            try (ResultSet rs = query.executeQuery()) {
                while (rs.next()) actual.add(rs.getString(1).toLowerCase(java.util.Locale.ROOT));
            }
        }
        if (!actual.equals(expected)) {
            throw new SQLException("MySQL/MariaDB " + table + " contains unexpected or missing indexes: expected " + expected + " but found " + actual + ".");
        }
    }

    private record JournalRow(String key, String hash, String state) {}

    private static JournalRow readRow(Connection connection, int version, int ordinal) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT statement_key,statement_hash,state FROM " + TABLE
                        + " WHERE migration_id=? AND statement_no=?")) {
            query.setInt(1, version);
            query.setInt(2, ordinal);
            try (ResultSet rs = query.executeQuery()) {
                return rs.next() ? new JournalRow(rs.getString(1), rs.getString(2), rs.getString(3)) : null;
            }
        }
    }

    private static void insertPending(Connection connection, int version, int ordinal,
                                      String key, String hash) throws SQLException {
        try (PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO " + TABLE + "(migration_id,statement_no,statement_key,statement_hash,state,"
                        + "started_at,completed_at,attempts,last_error_code,last_error_message) "
                        + "VALUES(?,?,?,?, 'PENDING',0,0,0,'','')")) {
            insert.setInt(1, version);
            insert.setInt(2, ordinal);
            insert.setString(3, key);
            insert.setString(4, hash);
            if (insert.executeUpdate() != 1) throw new SQLException("Could not persist PENDING migration journal row.");
        }
    }

    private static void markRunning(Connection connection, int version, int ordinal) throws SQLException {
        try (PreparedStatement update = connection.prepareStatement(
                "UPDATE " + TABLE + " SET state='RUNNING',started_at=?,completed_at=0,"
                        + "attempts=attempts+1,last_error_code='',last_error_message='' "
                        + "WHERE migration_id=? AND statement_no=? AND state IN ('PENDING','RUNNING')")) {
            update.setLong(1, System.currentTimeMillis());
            update.setInt(2, version);
            update.setInt(3, ordinal);
            if (update.executeUpdate() != 1) throw new SQLException("Could not transition migration journal row to RUNNING.");
        }
    }

    private static void markApplied(Connection connection, int version, int ordinal) throws SQLException {
        try (PreparedStatement update = connection.prepareStatement(
                "UPDATE " + TABLE + " SET state='APPLIED',completed_at=?,last_error_code='',last_error_message='' "
                        + "WHERE migration_id=? AND statement_no=? AND state IN ('RUNNING','APPLIED')")) {
            update.setLong(1, System.currentTimeMillis());
            update.setInt(2, version);
            update.setInt(3, ordinal);
            if (update.executeUpdate() != 1) throw new SQLException("Could not persist APPLIED migration journal state.");
        }
    }

    private static void recordFailure(Connection connection, int version, int ordinal, Throwable failure) {
        try (PreparedStatement update = connection.prepareStatement(
                "UPDATE " + TABLE + " SET last_error_code=?,last_error_message=? "
                        + "WHERE migration_id=? AND statement_no=? AND state='RUNNING'")) {
            String code = failure instanceof SQLException sqlFailure
                    ? Integer.toString(sqlFailure.getErrorCode()) : failure.getClass().getSimpleName();
            String message = failure.getMessage() == null ? "" : failure.getMessage();
            update.setString(1, code.substring(0, Math.min(64, code.length())));
            update.setString(2, message.substring(0, Math.min(1000, message.length())));
            update.setInt(3, version);
            update.setInt(4, ordinal);
            update.executeUpdate();
        } catch (SQLException journalFailure) {
            failure.addSuppressed(journalFailure);
        }
    }

    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required by the Java runtime.", impossible);
        }
    }
}
