package com.minesource.economy.core;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Fail-closed MySQL/MariaDB translation primitives for the Source Economy
 * SQLite migration catalog. The table, column, index and trigger translators
 * are intentionally narrow; unsupported syntax fails before bootstrap DDL.
 * Server certification still requires the final MySQL and MariaDB integration runs.
 */
final class MySqlMigrationDialect {
    private static final Pattern TRIGGER = Pattern.compile(
            "^\\s*CREATE\\s+TRIGGER(?:\\s+IF\\s+NOT\\s+EXISTS)?\\s+([A-Za-z_][A-Za-z0-9_]*)\\s+"
                    + "(BEFORE|AFTER|INSTEAD\\s+OF)\\s+"
                    + "(INSERT|UPDATE(?:\\s+OF\\s+[A-Za-z0-9_, ]+)?|DELETE)\\s+ON\\s+"
                    + "([A-Za-z_][A-Za-z0-9_]*)\\s*(?:WHEN\\s+([\\s\\S]*?))?\\s+"
                    + "BEGIN\\s+SELECT\\s+RAISE\\s*\\(\\s*ABORT\\s*,\\s*'((?:''|[^'])*)'\\s*\\)\\s*;\\s*END\\s*;?\\s*$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern DROP_TRIGGER = Pattern.compile(
            "^\\s*DROP\\s+TRIGGER(?:\\s+IF\\s+EXISTS)?\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*;?\\s*$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern DISTINCT_IDENTIFIERS = Pattern.compile(
            "(?i)([A-Za-z_][A-Za-z0-9_.]*)\\s+IS\\s+DISTINCT\\s+FROM\\s+([A-Za-z_][A-Za-z0-9_.]*)");
    private static final Pattern POSTGRES_GLOB_PREDICATE = Pattern.compile(
            "(?is)\\(([^()]+?)\\s+COLLATE\\s+\"C\"\\)\\s*~\\s*'((?:''|[^'])*)'");

    private MySqlMigrationDialect() {}

    record TriggerDefinition(String table, String timing, String event) {}

    static Map<String, String> collectTriggerTables(String[][] steps) throws SQLException {
        Map<String, String> tables = new HashMap<>();
        for (String[] step : steps) {
            for (String sql : step) {
                Matcher drop = DROP_TRIGGER.matcher(sql);
                if (drop.matches()) {
                    tables.remove(drop.group(1));
                    continue;
                }
                Matcher trigger = TRIGGER.matcher(sql);
                if (!trigger.matches()) continue;
                String name = trigger.group(1);
                String previous = tables.putIfAbsent(name, trigger.group(4));
                if (previous != null && !previous.equalsIgnoreCase(trigger.group(4))) {
                    throw new SQLException("MySQL/MariaDB trigger name is reused on different tables: " + name);
                }
            }
        }
        return Map.copyOf(tables);
    }


    /**
     * Returns every trigger name/table pair ever introduced by the migration
     * catalog, including triggers later removed by a DROP TRIGGER migration.
     * This is the allowlist for inspecting an older schema before it is upgraded.
     */
    static Map<String, String> collectHistoricalTriggerTables(String[][] steps) throws SQLException {
        Map<String, String> tables = new HashMap<>();
        for (String[] step : steps) {
            for (String sql : step) {
                Matcher trigger = TRIGGER.matcher(sql);
                if (!trigger.matches()) continue;
                String name = trigger.group(1).toLowerCase(java.util.Locale.ROOT);
                String table = trigger.group(4).toLowerCase(java.util.Locale.ROOT);
                String previous = tables.putIfAbsent(name, table);
                if (previous != null && !previous.equals(table)) {
                    throw new SQLException("MySQL/MariaDB historical trigger name is reused on different tables: "
                            + name);
                }
            }
        }
        return Map.copyOf(tables);
    }

    static Map<String, String> collectTriggerStatements(String[][] steps) throws SQLException {
        Map<String, String> statements = new java.util.LinkedHashMap<>();
        for (String[] step : steps) {
            for (String sql : step) {
                Matcher drop = DROP_TRIGGER.matcher(sql);
                if (drop.matches()) {
                    statements.remove(drop.group(1));
                    continue;
                }
                Matcher trigger = TRIGGER.matcher(sql);
                if (!trigger.matches()) continue;
                String name = trigger.group(1);
                String previous = statements.get(name);
                if (previous == null) {
                    statements.put(name, sql);
                    continue;
                }
                if (!previous.matches("(?is)^\\s*CREATE\\s+TRIGGER\\s+IF\\s+NOT\\s+EXISTS\\b[\\s\\S]*$")
                        || !sql.matches("(?is)^\\s*CREATE\\s+TRIGGER\\s+IF\\s+NOT\\s+EXISTS\\b[\\s\\S]*$")) {
                    throw new SQLException("MySQL/MariaDB trigger is duplicated without a stable IF NOT EXISTS contract: "
                            + name);
                }
                Matcher previousTrigger = TRIGGER.matcher(previous);
                if (!previousTrigger.matches()
                        || !previousTrigger.group(4).equalsIgnoreCase(trigger.group(4))
                        || !normalize(previousTrigger.group(2)).equals(normalize(trigger.group(2)))
                        || !normalize(previousTrigger.group(3)).equals(normalize(trigger.group(3)))
                        || !java.util.Objects.equals(previousTrigger.group(5), trigger.group(5))
                        || !previousTrigger.group(6).equals(trigger.group(6))) {
                    throw new SQLException("Repeated MySQL/MariaDB trigger name has conflicting definitions: " + name);
                }
            }
        }
        return Map.copyOf(statements);
    }

    static Map<String, TriggerDefinition> collectTriggerDefinitions(String[][] steps) throws SQLException {
        Map<String, TriggerDefinition> definitions = new HashMap<>();
        for (String[] step : steps) {
            for (String sql : step) {
                Matcher drop = DROP_TRIGGER.matcher(sql);
                if (drop.matches()) {
                    definitions.remove(drop.group(1));
                    continue;
                }
                Matcher trigger = TRIGGER.matcher(sql);
                if (!trigger.matches()) continue;
                String name = trigger.group(1);
                TriggerDefinition previous = definitions.get(name);
                if (previous != null) {
                    if (!previous.table().equalsIgnoreCase(trigger.group(4))) {
                        throw new SQLException("MySQL/MariaDB trigger name is reused on a different table: " + name);
                    }
                    if (!sql.matches("(?is)^\\s*CREATE\\s+TRIGGER\\s+IF\\s+NOT\\s+EXISTS\\b[\\s\\S]*$")) {
                        throw new SQLException("MySQL/MariaDB trigger is recreated without a preceding DROP TRIGGER: " + name);
                    }
                    continue;
                }
                definitions.put(name, new TriggerDefinition(trigger.group(4),
                        normalize(trigger.group(2)), normalize(trigger.group(3))));
            }
        }
        return Map.copyOf(definitions);
    }

    static boolean skipExistingTriggerIfRequested(Connection connection, String sql) throws SQLException {
        Matcher match = TRIGGER.matcher(sql);
        if (!match.matches()) return false;
        boolean ifNotExists = sql.matches("(?is)^\\s*CREATE\\s+TRIGGER\\s+IF\\s+NOT\\s+EXISTS\\b[\\s\\S]*$");
        String name = match.group(1);
        String expectedTable = match.group(4);
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT event_object_table FROM information_schema.triggers "
                        + "WHERE trigger_schema=DATABASE() AND trigger_name=?")) {
            query.setString(1, name);
            try (ResultSet rs = query.executeQuery()) {
                boolean found = false;
                while (rs.next()) {
                    found = true;
                    if (!expectedTable.equalsIgnoreCase(rs.getString(1))) {
                        throw new SQLException("MySQL/MariaDB trigger '" + name + "' already exists on unexpected table '"
                                + rs.getString(1) + "'; expected '" + expectedTable + "'.");
                    }
                }
                if (!found) return false;
                if (ifNotExists) {
                    // IF NOT EXISTS must not turn a same-name, same-table but
                    // semantically different trigger into a successful migration.
                    return triggerExistsAndMatches(connection, sql);
                }
                throw new SQLException("MySQL/MariaDB trigger '" + name
                        + "' already exists but the migration does not declare IF NOT EXISTS.");
            }
        }
    }


    /**
     * Verifies the complete translated trigger contract, not merely its name
     * and target table. A same-name trigger with a different timing, event or
     * body is a hard mismatch and must never satisfy journal recovery.
     */
    static boolean triggerExistsAndMatches(Connection connection, String sqliteStatement) throws SQLException {
        return triggerMatches(connection, sqliteStatement, true);
    }

    private static boolean triggerMatches(Connection connection, String sqliteStatement,
                                          boolean failOnMismatch) throws SQLException {
        Matcher source = TRIGGER.matcher(sqliteStatement);
        if (!source.matches()) {
            throw new SQLException("Unsupported source trigger supplied to catalog inspector.");
        }
        List<String> translated = translateTriggerStatement(sqliteStatement);
        if (translated.size() != 1) throw new SQLException("Unexpected translated trigger statement count.");
        String expectedBody = translated.get(0);
        String expectedTiming = normalize(source.group(2));
        String sourceEvent = normalize(source.group(3));
        String expectedEvent = sourceEvent.startsWith("UPDATE OF ") ? "UPDATE" : sourceEvent;
        String expectedTable = source.group(4);
        String expectedName = source.group(1);
        String query = "SELECT event_object_table,action_timing,event_manipulation,action_statement "
                + "FROM information_schema.triggers WHERE trigger_schema=DATABASE() AND trigger_name=?";
        try (PreparedStatement statement = connection.prepareStatement(query)) {
            statement.setString(1, expectedName);
            try (ResultSet rs = statement.executeQuery()) {
                if (!rs.next()) return false;
                String table = rs.getString("event_object_table");
                String timing = normalize(rs.getString("action_timing"));
                String event = normalize(rs.getString("event_manipulation"));
                String body = rs.getString("action_statement");
                boolean matches = expectedTable.equalsIgnoreCase(table) && expectedTiming.equals(timing)
                        && expectedEvent.equals(event)
                        && normalizeTriggerBody(extractTriggerBody(expectedBody))
                                .equals(normalizeTriggerBody(body));
                if (!matches && failOnMismatch) {
                    throw new SQLException("MySQL/MariaDB trigger '" + expectedName
                            + "' exists but its table, timing, event or body differs from the migration.");
                }
                if (rs.next()) {
                    throw new SQLException("MySQL/MariaDB returned duplicate catalog rows for trigger "
                            + expectedName + ".");
                }
                return matches;
            }
        }
    }

    private static boolean triggerExists(Connection connection, String triggerName) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT 1 FROM information_schema.triggers "
                        + "WHERE trigger_schema=DATABASE() AND trigger_name=?")) {
            query.setString(1, triggerName);
            try (ResultSet rs = query.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static String extractTriggerBody(String createStatement) throws SQLException {
        Matcher body = Pattern.compile("(?is)\\bFOR\\s+EACH\\s+ROW\\s+(BEGIN[\\s\\S]*END)\\s*$")
                .matcher(createStatement);
        if (!body.find()) throw new SQLException("Could not extract translated MySQL/MariaDB trigger body.");
        return body.group(1);
    }

    private static String normalizeTriggerBody(String body) {
        if (body == null) return "";
        String value = body.trim();
        if (value.matches("(?is)^BEGIN\\b[\\s\\S]*\\bEND\\s*;?$")) {
            value = value.replaceFirst("(?is)^BEGIN\\b", "")
                    .replaceFirst("(?is)\\bEND\\s*;?$", "").trim();
        }
        while (value.endsWith(";")) value = value.substring(0, value.length() - 1).trim();
        StringBuilder normalized = new StringBuilder(value.length());
        boolean quoted = false;
        boolean pendingSpace = false;
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (quoted) {
                normalized.append(ch);
                if (ch == '\'' && i + 1 < value.length() && value.charAt(i + 1) == '\'') {
                    normalized.append(value.charAt(++i));
                } else if (ch == '\'') quoted = false;
            } else if (ch == '\'') {
                if (pendingSpace && normalized.length() > 0) normalized.append(' ');
                pendingSpace = false;
                quoted = true;
                normalized.append(ch);
            } else if (Character.isWhitespace(ch)) {
                pendingSpace = true;
            } else {
                if (pendingSpace && normalized.length() > 0) normalized.append(' ');
                pendingSpace = false;
                normalized.append(Character.toLowerCase(ch));
            }
        }
        if (quoted) return "";
        return normalized.toString().trim();
    }

    static List<String> translateTriggerStatement(String sql) throws SQLException {
        Matcher drop = DROP_TRIGGER.matcher(sql);
        if (drop.matches()) return List.of("DROP TRIGGER IF EXISTS " + drop.group(1));

        Matcher trigger = TRIGGER.matcher(sql);
        if (!trigger.matches()) {
            throw new SQLException("MySQL/MariaDB trigger translator received an unsupported statement: " + sql);
        }
        String name = trigger.group(1);
        String timing = normalize(trigger.group(2));
        String sourceEvent = normalize(trigger.group(3));
        String event = sourceEvent.startsWith("UPDATE OF ") ? "UPDATE" : sourceEvent;
        String table = trigger.group(4);
        String condition = trigger.group(5);
        String message = trigger.group(6).replace("''", "'");
        if ("INSTEAD OF".equals(timing)) {
            throw new SQLException("MySQL/MariaDB does not support INSTEAD OF triggers: " + name);
        }
        String translatedCondition = condition == null || condition.isBlank()
                ? null : translateCondition(condition, name);
        if (sourceEvent.startsWith("UPDATE OF ")) {
            String columns = sourceEvent.substring("UPDATE OF ".length());
            for (String column : columns.split(",")) {
                if (!column.trim().matches("[A-Za-z_][A-Za-z0-9_]*")) {
                    throw new SQLException("Invalid UPDATE OF column in trigger " + name);
                }
            }
            if (translatedCondition == null) {
                throw new SQLException("UPDATE OF trigger has no invariant predicate for safe MySQL/MariaDB mapping: "
                        + name);
            }
            // MySQL-family engines cannot observe the original SET column list.
            // Enforce the row invariant on every UPDATE instead of comparing
            // OLD/NEW values: same-value assignments must not bypass it.
            // Existing rows are checked before this trigger is installed.
        }
        if (message.length() > 128) {
            throw new SQLException("MySQL/MariaDB SIGNAL message exceeds the 128-character limit: " + name);
        }

        StringBuilder statement = new StringBuilder("CREATE TRIGGER ").append(name).append(' ')
                .append(timing).append(' ').append(event).append(" ON ").append(table)
                .append(" FOR EACH ROW BEGIN ");
        if (translatedCondition != null) {
            statement.append("IF (").append(translatedCondition).append(") THEN ");
        }
        statement.append("SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = '")
                .append(message.replace("'", "''")).append("';");
        if (translatedCondition != null) statement.append(" END IF;");
        statement.append(" END");
        return List.of(statement.toString());
    }

    static String translateCheckExpression(String expression) throws SQLException {
        return translateExpression(expression, "CHECK constraint");
    }

    private static String translateCondition(String condition, String triggerName) throws SQLException {
        return translateExpression(condition, "trigger " + triggerName);
    }

    private static String translateExpression(String source, String context) throws SQLException {
        if (source.matches("(?is).*\\bCOLLATE\\s+NOCASE\\b.*")) {
            throw new SQLException("SQLite NOCASE expression needs an explicit byte-equivalent "
                    + "MySQL/MariaDB mapping: " + context);
        }
        // SQLite uses IS/IS NOT for null-safe row-value comparison. MySQL-family
        // engines express the same semantics with the null-safe <=> operator.
        Matcher rowComparison = Pattern.compile(
                "(?i)\\b(OLD|NEW)\\.([A-Za-z_][A-Za-z0-9_]*)\\s+IS\\s+(NOT\\s+)?(OLD|NEW)\\.([A-Za-z_][A-Za-z0-9_]*)")
                .matcher(source);
        StringBuffer normalized = new StringBuffer();
        while (rowComparison.find()) {
            String equality = rowComparison.group(1) + "." + rowComparison.group(2)
                    + " <=> " + rowComparison.group(4) + "." + rowComparison.group(5);
            String replacement = rowComparison.group(3) == null
                    ? "(" + equality + ")" : "NOT (" + equality + ")";
            rowComparison.appendReplacement(normalized, Matcher.quoteReplacement(replacement));
        }
        rowComparison.appendTail(normalized);
        String translated = PostgreSqlMigrationDialect.translateCheckExpression(normalized.toString());
        Matcher glob = POSTGRES_GLOB_PREDICATE.matcher(translated);
        StringBuffer globbed = new StringBuffer();
        while (glob.find()) {
            String expression = glob.group(1).trim();
            String regex = glob.group(2).replace("''", "'");
            if (regex.length() > 512 || regex.indexOf('\\') >= 0) {
                throw new SQLException("Unsupported SQLite GLOB regular expression in " + context);
            }
            // REGEXP_LIKE is unavailable on supported MariaDB 10.x releases.
            // BINARY operands make REGEXP case-sensitive on both MySQL and MariaDB.
            String replacement = "(BINARY (" + expression + ") REGEXP BINARY '"
                    + regex.replace("'", "''") + "')";
            glob.appendReplacement(globbed, Matcher.quoteReplacement(replacement));
        }
        glob.appendTail(globbed);
        translated = globbed.toString();
        translated = translated.replaceAll("(?i)AS\\s+DOUBLE\\s+PRECISION\\)", "AS DOUBLE)");
        translated = translated.replaceAll("(?i)\\bLENGTH\\s*\\(", "CHAR_LENGTH(");
        Matcher distinct = DISTINCT_IDENTIFIERS.matcher(translated);
        StringBuffer output = new StringBuffer();
        while (distinct.find()) {
            String replacement = "NOT (" + distinct.group(1) + " <=> " + distinct.group(2) + ")";
            distinct.appendReplacement(output, Matcher.quoteReplacement(replacement));
        }
        distinct.appendTail(output);
        translated = output.toString();
        if (translated.matches("(?is).*\\bIS\\s+DISTINCT\\s+FROM\\b.*")
                || translated.matches("(?is).*\\bCOLLATE\\s+\"C\".*")
                || translated.contains("~")) {
            throw new SQLException("Unsupported expression remains after MySQL/MariaDB translation: "
                    + context + " (" + translated + ").");
        }
        return translated;
    }


    private static final Pattern INDEX = Pattern.compile(
            "^\\s*CREATE\\s+(UNIQUE\\s+)?INDEX(?:\\s+IF\\s+NOT\\s+EXISTS)?\\s+"
                    + "([A-Za-z_][A-Za-z0-9_]*)\\s+ON\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*"
                    + "\\(([^()]+)\\)(?:\\s+WHERE\\s+([\\s\\S]+?))?\\s*;?\\s*$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern INDEX_COLUMN = Pattern.compile(
            "^\\s*([A-Za-z_][A-Za-z0-9_]*)(?:\\s+COLLATE\\s+NOCASE)?(?:\\s+(ASC|DESC))?\\s*$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern NOT_NULL_PREDICATE = Pattern.compile(
            "^\\s*([A-Za-z_][A-Za-z0-9_]*)\\s+IS\\s+NOT\\s+NULL\\s*$",
            Pattern.CASE_INSENSITIVE);

    record IndexDefinition(String name, String table, boolean unique, List<String> columns) {}

    /**
     * Translates the deliberately narrow SQLite index grammar. Partial unique
     * indexes are equivalent only when their predicate is a single IS NOT NULL
     * test on a column included in the key: MySQL and MariaDB UNIQUE indexes
     * already permit multiple NULL key values. All other predicates fail closed.
     */
    static String translateIndexStatement(String sql) throws SQLException {
        Matcher match = INDEX.matcher(sql);
        if (!match.matches()) {
            throw new SQLException("Unsupported MySQL/MariaDB index statement: " + sql);
        }
        boolean unique = match.group(1) != null;
        String name = match.group(2);
        String table = match.group(3);
        String[] sourceColumns = match.group(4).split(",");
        java.util.ArrayList<String> columns = new java.util.ArrayList<>();
        for (String sourceColumn : sourceColumns) {
            Matcher column = INDEX_COLUMN.matcher(sourceColumn);
            if (!column.matches()) {
                throw new SQLException("Unsupported index expression or collation in " + name
                        + ": " + sourceColumn);
            }
            boolean noCase = sourceColumn.matches("(?is).*\\bCOLLATE\\s+NOCASE\\b.*");
            if (noCase && (unique || !"idx_players_name".equalsIgnoreCase(name)
                    || !"players".equalsIgnoreCase(table) || sourceColumns.length != 1
                    || !"name".equalsIgnoreCase(column.group(1)))) {
                throw new SQLException("SQLite NOCASE index semantics have no proven MySQL/MariaDB mapping: " + name);
            }
            // The only NOCASE index in this catalog is a non-unique players.name
            // lookup index. Every name lookup uses SqlDialect.lower() (ASCII-only
            // folding); all other player joins are by UUID. No query relies on the
            // index's collation or ordering, so a binary access index is equivalent.
            columns.add(column.group(1) + (column.group(2) == null ? "" : " " + normalize(column.group(2))));
        }
        String predicate = match.group(5);
        if (predicate != null) {
            if (!unique) {
                throw new SQLException("Non-unique partial indexes cannot be translated without changing semantics: "
                        + name);
            }
            Matcher notNull = NOT_NULL_PREDICATE.matcher(predicate);
            if (!notNull.matches()) {
                throw new SQLException("Unsupported partial unique index predicate in " + name + ": " + predicate);
            }
            String predicateColumn = notNull.group(1);
            boolean included = columns.stream().anyMatch(c ->
                    c.equalsIgnoreCase(predicateColumn)
                            || c.toLowerCase(java.util.Locale.ROOT).startsWith(
                                    predicateColumn.toLowerCase(java.util.Locale.ROOT) + " "));
            if (!included) {
                throw new SQLException("Partial unique index predicate column is not part of its key: " + name);
            }
            // MySQL/MariaDB UNIQUE indexes allow multiple NULLs; rows with NULL
            // in this key component therefore remain unconstrained, as in SQLite.
        }
        return "CREATE " + (unique ? "UNIQUE " : "") + "INDEX " + name
                + " ON " + table + " (" + String.join(", ", columns) + ")";
    }

    static IndexDefinition parseIndexDefinition(String sql) throws SQLException {
        Matcher match = INDEX.matcher(sql);
        if (!match.matches()) {
            throw new SQLException("Unsupported MySQL/MariaDB index definition: " + sql);
        }
        String translated = translateIndexStatement(sql);
        Matcher parsed = Pattern.compile("(?is)^CREATE\\s+(UNIQUE\\s+)?INDEX\\s+"
                + "([A-Za-z_][A-Za-z0-9_]*)\\s+ON\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*\\((.*)\\)$")
                .matcher(translated);
        if (!parsed.matches()) throw new SQLException("Could not normalize index definition: " + sql);
        java.util.ArrayList<String> columns = new java.util.ArrayList<>();
        for (String column : parsed.group(4).split(",")) columns.add(column.trim());
        return new IndexDefinition(parsed.group(2), parsed.group(3), parsed.group(1) != null,
                List.copyOf(columns));
    }




    static boolean foreignKeyExistsAndMatches(Connection connection, Migrations.ForeignKey expected)
            throws SQLException {
        String query = "SELECT kcu.referenced_table_name,kcu.referenced_column_name,"
                + "rc.delete_rule,rc.update_rule FROM information_schema.key_column_usage kcu "
                + "JOIN information_schema.referential_constraints rc "
                + "ON rc.constraint_schema=kcu.constraint_schema AND rc.constraint_name=kcu.constraint_name "
                + "AND rc.table_name=kcu.table_name "
                + "WHERE kcu.constraint_schema=DATABASE() AND kcu.table_name=? "
                + "AND kcu.column_name=? AND kcu.referenced_table_name IS NOT NULL";
        try (PreparedStatement statement = connection.prepareStatement(query)) {
            statement.setString(1, expected.table());
            statement.setString(2, expected.column());
            try (ResultSet rs = statement.executeQuery()) {
                boolean found = false;
                while (rs.next()) {
                    if (!expected.referencedTable().equalsIgnoreCase(rs.getString(1))
                            || !expected.referencedColumn().equalsIgnoreCase(rs.getString(2))) {
                        throw new SQLException("MySQL/MariaDB foreign key on " + expected.table() + "."
                                + expected.column() + " references an unexpected target.");
                    }
                    if (!matchesForeignKeyAction(expected.deleteAction(), rs.getString(3))
                            || !matchesForeignKeyAction(expected.updateAction(), rs.getString(4))) {
                        throw new SQLException("MySQL/MariaDB foreign key actions differ for "
                                + expected.table() + "." + expected.column() + ".");
                    }
                    if (found) throw new SQLException("Duplicate foreign keys found for "
                            + expected.table() + "." + expected.column() + ".");
                    found = true;
                }
                return found;
            }
        }
    }

    private static boolean matchesForeignKeyAction(String expected, String actual) {
        if (actual == null) return false;
        return switch (expected) {
            case "a", "r" -> "RESTRICT".equalsIgnoreCase(actual) || "NO ACTION".equalsIgnoreCase(actual);
            case "c" -> "CASCADE".equalsIgnoreCase(actual);
            case "n" -> "SET NULL".equalsIgnoreCase(actual);
            case "d" -> "SET DEFAULT".equalsIgnoreCase(actual);
            default -> false;
        };
    }

    static boolean checkConstraintExistsAndMatches(Connection connection, String table, String name,
                                                    String sqliteExpression) throws SQLException {
        if (table == null || !table.matches("[A-Za-z_][A-Za-z0-9_]*")
                || name == null || !name.matches("[A-Za-z_][A-Za-z0-9_]*")) {
            throw new SQLException("Invalid MySQL/MariaDB CHECK catalog identifier.");
        }
        String expected = normalizeCheckClause(translateCheckExpression(sqliteExpression));
        String product = connection.getMetaData().getDatabaseProductName();
        boolean mysql = product != null && product.toLowerCase(java.util.Locale.ROOT).contains("mysql")
                && !product.toLowerCase(java.util.Locale.ROOT).contains("mariadb");
        boolean mariadb = product != null && product.toLowerCase(java.util.Locale.ROOT).contains("mariadb");
        if (!mysql && !mariadb) throw new SQLException("Unknown SQL product while inspecting CHECK enforcement.");
        String query = mysql
                ? "SELECT tc.table_name,cc.check_clause,tc.enforced FROM information_schema.table_constraints tc "
                        + "JOIN information_schema.check_constraints cc "
                        + "ON cc.constraint_schema=tc.constraint_schema AND cc.constraint_name=tc.constraint_name "
                        + "WHERE tc.constraint_schema=DATABASE() AND tc.constraint_type='CHECK' "
                        + "AND tc.table_name=? AND tc.constraint_name=?"
                : "SELECT tc.table_name,cc.check_clause FROM information_schema.table_constraints tc "
                        + "JOIN information_schema.check_constraints cc "
                        + "ON cc.constraint_schema=tc.constraint_schema AND cc.constraint_name=tc.constraint_name "
                        + "WHERE tc.constraint_schema=DATABASE() AND tc.constraint_type='CHECK' "
                        + "AND tc.table_name=? AND tc.constraint_name=?";
        try (PreparedStatement statement = connection.prepareStatement(query)) {
            statement.setString(1, table);
            statement.setString(2, name);
            try (ResultSet rs = statement.executeQuery()) {
                if (!rs.next()) return false;
                String actualTable = rs.getString(1);
                String actual = normalizeCheckClause(rs.getString(2));
                if (!table.equalsIgnoreCase(actualTable) || !expected.equals(actual)) {
                    throw new SQLException("MySQL/MariaDB CHECK constraint '" + name
                            + "' differs from the translated migration expression: expected=" + expected
                            + ", actual=" + actual + ".");
                }
                if (mysql && !"YES".equalsIgnoreCase(rs.getString(3))) {
                    throw new SQLException("MySQL CHECK constraint '" + name + "' exists but is NOT ENFORCED.");
                }
                if (rs.next()) throw new SQLException("Duplicate CHECK catalog rows for " + name + ".");
                return true;
            }
        }
    }

    private static String normalizeCheckClause(String expression) throws SQLException {
        if (expression == null || expression.isBlank()) {
            throw new SQLException("MySQL/MariaDB returned an empty CHECK expression.");
        }
        String value = expression.trim().replace("\\'", "'")
                .replaceAll("(?i)_utf8mb4(?=')", "");
        while (hasSingleOuterParentheses(value)) value = value.substring(1, value.length() - 1).trim();
        StringBuilder normalized = new StringBuilder(value.length());
        boolean singleQuoted = false;
        char identifierQuote = 0;
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (singleQuoted) {
                normalized.append(ch);
                if (ch == '\'' && i + 1 < value.length() && value.charAt(i + 1) == '\'') {
                    normalized.append(value.charAt(++i));
                } else if (ch == '\'') singleQuoted = false;
            } else if (identifierQuote != 0) {
                if (ch == identifierQuote) {
                    if (i + 1 < value.length() && value.charAt(i + 1) == identifierQuote) {
                        normalized.append(Character.toLowerCase(ch));
                        i++;
                    } else {
                        identifierQuote = 0;
                    }
                } else {
                    normalized.append(Character.toLowerCase(ch));
                }
            } else if (ch == '\'') {
                singleQuoted = true;
                normalized.append(ch);
            } else if (ch == '`' || ch == '"') {
                identifierQuote = ch;
            } else if (!Character.isWhitespace(ch)) {
                normalized.append(Character.toLowerCase(ch));
            }
        }
        if (singleQuoted || identifierQuote != 0) {
            throw new SQLException("Unbalanced quote in CHECK catalog expression.");
        }
        return normalized.toString();
    }

    private static boolean hasSingleOuterParentheses(String expression) {
        if (expression.length() < 2 || expression.charAt(0) != '('
                || expression.charAt(expression.length() - 1) != ')') return false;
        int depth = 0;
        boolean single = false;
        boolean quoted = false;
        for (int i = 0; i < expression.length(); i++) {
            char ch = expression.charAt(i);
            if (single) {
                if (ch == '\'' && i + 1 < expression.length() && expression.charAt(i + 1) == '\'') i++;
                else if (ch == '\'') single = false;
                continue;
            }
            if (quoted) {
                if (ch == '"' && i + 1 < expression.length() && expression.charAt(i + 1) == '"') i++;
                else if (ch == '"') quoted = false;
                continue;
            }
            if (ch == '\'') single = true;
            else if (ch == '"') quoted = true;
            else if (ch == '(') depth++;
            else if (ch == ')' && --depth == 0 && i != expression.length() - 1) return false;
        }
        return depth == 0 && !single && !quoted;
    }

    /**
     * Exact catalog check for the simple-column index subset emitted above.
     * Returns false only when the named index is absent; any shape mismatch is
     * an error so journal recovery cannot mistake a same-name object for success.
     */
    static boolean indexExistsAndMatches(Connection connection, IndexDefinition expected) throws SQLException {
        String query = "SELECT table_name, non_unique, seq_in_index, column_name, collation, index_type, sub_part "
                + "FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name=? AND index_name=? "
                + "ORDER BY seq_in_index";
        try (PreparedStatement statement = connection.prepareStatement(query)) {
            statement.setString(1, expected.table());
            statement.setString(2, expected.name());
            try (ResultSet rs = statement.executeQuery()) {
                int position = 0;
                while (rs.next()) {
                    if (!expected.table().equalsIgnoreCase(rs.getString("table_name"))) {
                        throw new SQLException("Index '" + expected.name() + "' exists on unexpected table.");
                    }
                    if ((rs.getInt("non_unique") == 0) != expected.unique()) {
                        throw new SQLException("Index '" + expected.name() + "' has unexpected uniqueness.");
                    }
                    if (!"BTREE".equalsIgnoreCase(rs.getString("index_type"))) {
                        throw new SQLException("Index '" + expected.name() + "' uses an unexpected index type.");
                    }
                    if (rs.getObject("sub_part") != null) {
                        throw new SQLException("Index '" + expected.name() + "' unexpectedly uses a prefix key.");
                    }
                    if (position >= expected.columns().size()) {
                        throw new SQLException("Index '" + expected.name() + "' has extra key columns.");
                    }
                    String actualColumn = rs.getString("column_name");
                    String actualDirection = rs.getString("collation");
                    String expectedColumn = expected.columns().get(position);
                    Matcher expectedPart = INDEX_COLUMN.matcher(expectedColumn);
                    if (!expectedPart.matches() || actualColumn == null
                            || !expectedPart.group(1).equalsIgnoreCase(actualColumn)) {
                        throw new SQLException("Index '" + expected.name() + "' key column "
                                + (position + 1) + " does not match.");
                    }
                    String direction = expectedPart.group(2);
                    String expectedDirection = direction == null || "ASC".equalsIgnoreCase(direction) ? "A" : "D";
                    if (!expectedDirection.equalsIgnoreCase(actualDirection == null ? "" : actualDirection)) {
                        throw new SQLException("Index '" + expected.name() + "' key direction does not match.");
                    }
                    position++;
                }
                if (position == 0) return false;
                if (position != expected.columns().size()) {
                    throw new SQLException("Index '" + expected.name() + "' is missing key columns.");
                }
                return true;
            }
        }
    }


    private static String requiredBinaryNoPadCollation(Connection connection) throws SQLException {
        String product = connection.getMetaData().getDatabaseProductName();
        if (product != null && product.toLowerCase(java.util.Locale.ROOT).contains("mariadb")) {
            String collation = null;
            try (PreparedStatement query = connection.prepareStatement(
                    "SELECT collation_name FROM information_schema.collations "
                            + "WHERE character_set_name='utf8mb4' AND LOWER(collation_name)='utf8mb4_nopad_bin'");
                 ResultSet rs = query.executeQuery()) {
                if (rs.next()) collation = rs.getString(1);
            }
            if (collation == null || !collation.matches("[A-Za-z0-9_]{1,64}")) {
                throw new SQLException("MariaDB requires utf8mb4_nopad_bin for DDL; no compatible NO PAD collation exists.");
            }
            try (Statement statement = connection.createStatement();
                 ResultSet rs = statement.executeQuery("SELECT "
                         + "(_utf8mb4'a ' COLLATE " + collation + ") = "
                         + "(_utf8mb4'a' COLLATE " + collation + ")")) {
                if (!rs.next() || rs.getInt(1) != 0) {
                    throw new SQLException("MariaDB collation " + collation + " does not preserve trailing spaces.");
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
            if (!rs.next()) throw new SQLException("No utf8mb4 binary NO PAD collation is available for MySQL DDL.");
            String collation = rs.getString(1);
            if (collation == null || !collation.matches("[A-Za-z0-9_]{1,64}") || rs.next()) {
                throw new SQLException("MySQL returned an invalid or ambiguous binary NO PAD collation.");
            }
            return collation;
        }
    }

    private static final Pattern CREATE_TABLE = Pattern.compile(
            "^\\s*CREATE\\s+TABLE(\\s+IF\\s+NOT\\s+EXISTS)?\\s+"
                    + "([A-Za-z_][A-Za-z0-9_]*)\\s*\\(([\\s\\S]*)\\)\\s*;?\\s*$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern ALTER_ADD_COLUMN = Pattern.compile(
            "^\\s*ALTER\\s+TABLE\\s+([A-Za-z_][A-Za-z0-9_]*)\\s+ADD\\s+COLUMN\\s+"
                    + "([A-Za-z_][A-Za-z0-9_]*)\\s+(TEXT|INTEGER|REAL)\\b([\\s\\S]*)$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern COLUMN_PREFIX = Pattern.compile(
            "^\\s*([A-Za-z_][A-Za-z0-9_]*)\\s+(TEXT|INTEGER|REAL)\\b([\\s\\S]*)$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern INLINE_REFERENCE = Pattern.compile(
            "(?is)\\s+REFERENCES\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*"
                    + "\\(\\s*([A-Za-z_][A-Za-z0-9_]*)\\s*\\)"
                    + "(?:\\s+ON\\s+DELETE\\s+(NO\\s+ACTION|RESTRICT|CASCADE|SET\\s+NULL|SET\\s+DEFAULT))?"
                    + "(?:\\s+ON\\s+UPDATE\\s+(NO\\s+ACTION|RESTRICT|CASCADE|SET\\s+NULL|SET\\s+DEFAULT))?",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern TABLE_REFERENCE = Pattern.compile(
            "(?is)^\\s*(?:CONSTRAINT\\s+([A-Za-z_][A-Za-z0-9_]*)\\s+)?FOREIGN\\s+KEY\\s*"
                    + "\\(\\s*([A-Za-z_][A-Za-z0-9_]*)\\s*\\)\\s+REFERENCES\\s+"
                    + "([A-Za-z_][A-Za-z0-9_]*)\\s*\\(\\s*([A-Za-z_][A-Za-z0-9_]*)\\s*\\)"
                    + "(?:\\s+ON\\s+DELETE\\s+(NO\\s+ACTION|RESTRICT|CASCADE|SET\\s+NULL|SET\\s+DEFAULT))?"
                    + "(?:\\s+ON\\s+UPDATE\\s+(NO\\s+ACTION|RESTRICT|CASCADE|SET\\s+NULL|SET\\s+DEFAULT))?\\s*$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern CHECK_CLAUSE = Pattern.compile("(?is)\\bCHECK\\s*\\(");
    private record ColumnCheckTranslation(String definition, String tableConstraint) {}
    private static final Pattern NAMED_CHECK = Pattern.compile(
            "(?is)\\bCONSTRAINT\\s+([A-Za-z_][A-Za-z0-9_]*)\\s+CHECK\\s*\\(");

    /**
     * Translates one catalog statement into one or more MySQL/MariaDB statements.
     * Unknown DDL is rejected; it is never forwarded as if SQLite syntax were portable.
     */
    static List<String> translateStatement(Connection connection, String sql, Map<String, String> triggerTables) throws SQLException {
        if (connection == null || connection.isClosed()) throw new SQLException("A live MySQL/MariaDB connection is required for DDL translation.");
        Matcher trigger = TRIGGER.matcher(sql);
        if (trigger.matches()) return translateTriggerStatement(sql);
        Matcher dropTrigger = DROP_TRIGGER.matcher(sql);
        if (dropTrigger.matches()) return translateTriggerStatement(sql);
        Matcher create = CREATE_TABLE.matcher(sql);
        if (create.matches()) {
            String collation = requiredBinaryNoPadCollation(connection);
            return List.of(translateCreateTable(sql, create, collation));
        }
        Matcher alter = ALTER_ADD_COLUMN.matcher(sql);
        if (alter.matches()) return List.of(translateAlterAddColumn(sql, alter));
        Matcher index = INDEX.matcher(sql);
        if (index.matches()) return List.of(translateIndexStatement(sql));
        if (sql.matches("(?is)^\\s*(?:CREATE|ALTER|DROP)\\b[\\s\\S]*$")) {
            throw new SQLException("Unsupported MySQL/MariaDB migration DDL; refusing unsafe passthrough: " + sql);
        }
        if (sql.matches("(?is)^\\s*(?:INSERT|UPDATE|DELETE)\\b[\\s\\S]*$")) {
            return List.of(translateDmlStatement(sql));
        }
        throw new SQLException("Unsupported MySQL/MariaDB migration statement; refusing unsafe passthrough: " + sql);
    }


    /**
     * Executes a planned source statement without relying on MySQL's silent
     * IF NOT EXISTS behavior for objects whose exact inspector is not ready.
     * Journal state transitions remain the caller's responsibility.
     */
    static void executePlannedStatement(Connection connection,
                                         MySqlMigrationJournal.PlannedStatement planned,
                                         Map<String, String> triggerTables) throws SQLException {
        MySqlMigrationJournal.ObjectState state = inspectObject(connection, planned);
        if (state == MySqlMigrationJournal.ObjectState.UNKNOWN
                && planned.recoveryPolicy() == MySqlMigrationJournal.RecoveryPolicy.INSPECT_OBJECT) {
            throw new SQLException("No exact MySQL/MariaDB inspector is available for " + planned.key() + ".");
        }

        Matcher updateTrigger = TRIGGER.matcher(planned.sql());
        if (updateTrigger.matches() && normalize(updateTrigger.group(3)).startsWith("UPDATE OF ")) {
            verifyUpdateTriggerPreconditions(connection, updateTrigger);
        }
        if (state == MySqlMigrationJournal.ObjectState.PRESENT) return;

        Matcher create = CREATE_TABLE.matcher(planned.sql());
        if (create.matches() && tableExists(connection, create.group(2))) {
            throw new SQLException("MySQL/MariaDB table already exists but has no exact recovery inspector: "
                    + create.group(2) + ".");
        }
        Matcher alter = ALTER_ADD_COLUMN.matcher(planned.sql());
        if (alter.matches() && columnExists(connection, alter.group(1), alter.group(2))) {
            throw new SQLException("MySQL/MariaDB column already exists but has no exact recovery inspector: "
                    + alter.group(1) + "." + alter.group(2) + ".");
        }
        for (String translated : translateStatement(connection, planned.sql(), triggerTables)) {
            try (Statement statement = connection.createStatement()) {
                statement.execute(translated);
            }
        }
    }

    /**
     * MySQL-family triggers cannot observe SQLite's UPDATE OF column list.
     * The translated trigger therefore evaluates its invariant on every UPDATE.
     * Before installation, reject existing rows that would make an unrelated
     * UPDATE fail that invariant. Predicates involving OLD describe transitions
     * rather than static row validity and are intentionally excluded.
     */
    private static void verifyUpdateTriggerPreconditions(Connection connection, Matcher trigger)
            throws SQLException {
        String condition = trigger.group(5);
        if (condition == null || condition.isBlank()
                || condition.matches("(?is).*\\bOLD\\s*\\.[A-Za-z_][A-Za-z0-9_]*.*")) {
            return;
        }
        String translated = translateCondition(condition, trigger.group(1));
        translated = translated.replaceAll("(?i)\\bNEW\\s*\\.\\s*([A-Za-z_][A-Za-z0-9_]*)",
                "source_row.$1");
        if (translated.matches("(?is).*\\b(?:NEW|OLD)\\s*\\..*")) {
            throw new SQLException("Cannot safely validate existing rows before installing UPDATE OF trigger "
                    + trigger.group(1) + ".");
        }
        String table = trigger.group(4);
        String query = "SELECT 1 FROM " + table + " AS source_row WHERE (" + translated + ") LIMIT 1";
        try (Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(query)) {
            if (rs.next()) {
                throw new SQLException("Existing rows violate the invariant enforced by UPDATE OF trigger '"
                        + trigger.group(1) + "' on " + table
                        + "; reconcile those rows before enabling MySQL/MariaDB migration support.");
            }
        }
    }

    private static boolean tableExists(Connection connection, String table) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT 1 FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name=?")) {
            query.setString(1, table);
            try (ResultSet rs = query.executeQuery()) { return rs.next(); }
        }
    }

    private static boolean columnExists(Connection connection, String table, String column) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE() "
                        + "AND table_name=? AND column_name=?")) {
            query.setString(1, table);
            query.setString(2, column);
            try (ResultSet rs = query.executeQuery()) { return rs.next(); }
        }
    }

    static MySqlMigrationJournal.RecoveryPolicy recoveryPolicyForStatement(String sql) throws SQLException {
        if (TRIGGER.matcher(sql).matches()) {
            translateTriggerStatement(sql);
            return MySqlMigrationJournal.RecoveryPolicy.INSPECT_OBJECT;
        }
        if (DROP_TRIGGER.matcher(sql).matches()) {
            translateTriggerStatement(sql);
            return MySqlMigrationJournal.RecoveryPolicy.INSPECT_OBJECT;
        }
        Matcher index = INDEX.matcher(sql);
        if (index.matches()) {
            translateIndexStatement(sql);
            return MySqlMigrationJournal.RecoveryPolicy.INSPECT_OBJECT;
        }
        Matcher create = CREATE_TABLE.matcher(sql);
        if (create.matches()) {
            translateCreateTable(sql, create, "utf8mb4_nopad_bin");
            return MySqlMigrationJournal.RecoveryPolicy.INSPECT_OBJECT;
        }
        Matcher alter = ALTER_ADD_COLUMN.matcher(sql);
        if (alter.matches()) {
            translateAlterAddColumn(sql, alter);
            return MySqlMigrationJournal.RecoveryPolicy.INSPECT_OBJECT;
        }
        if (sql.matches("(?is)^\\s*INSERT\\b[\\s\\S]*$")) {
            translateDmlStatement(sql);
            // An INSERT ... SELECT can have committed before the connection is
            // lost but before its journal row reaches APPLIED. Replaying it may
            // duplicate rows or hit a unique constraint. Keep first execution
            // automatic, but require operator reconciliation after an ambiguous
            // outcome unless the migration has an exact object-level inspector.
            return MySqlMigrationJournal.RecoveryPolicy.MANUAL_ONLY;
        }
        if (sql.matches("(?is)^\\s*UPDATE\\b[\\s\\S]*$")) {
            translateDmlStatement(sql);
            if (!isKnownIdempotentUpdate(sql)) {
                throw new SQLException("MySQL/MariaDB migration UPDATE has no explicit idempotency proof: " + sql);
            }
            return MySqlMigrationJournal.RecoveryPolicy.RETRY_IDEMPOTENT;
        }
        if (sql.matches("(?is)^\\s*DELETE\\b[\\s\\S]*$")) {
            throw new SQLException("MySQL/MariaDB migration DELETE requires an explicit recovery inspector: " + sql);
        }
        throw new SQLException("No recovery policy exists for MySQL/MariaDB migration statement: " + sql);
    }

    /**
     * Explicit allowlist of historical UPDATEs whose assignments and predicates
     * make replay safe after an ambiguous connection loss. New migration DML must
     * earn its recovery policy instead of inheriting one from its SQL verb.
     */
    private static boolean isKnownIdempotentUpdate(String sql) {
        String normalized = sql.replaceAll("\\s+", " ").trim();
        return normalized.equals("UPDATE bank_accounts SET interest_enabled=0")
                || normalized.equals("UPDATE company_ledger SET kind='LEGACY_SALE' WHERE kind='SALE'")
                || normalized.equals("UPDATE company_ledger SET kind='LEGACY_FEE' WHERE kind='TAX'")
                || normalized.equals("UPDATE companies SET legacy_distributable_profit=distributable_profit,"
                        + "distributable_profit='0' WHERE CAST(distributable_profit AS NUMERIC)>0")
                || normalized.equals("UPDATE economic_operations SET state='COMMITTED',"
                        + "result=(SELECT r.amount FROM bank_interest_runs r WHERE economic_operations.operation_id="
                        + "'legacy-bank-interest:' || r.account || ':' || r.period_key),"
                        + "completed_at=MAX(created,1) WHERE kind='LEGACY_BANK_INTEREST' AND state='PENDING'")
                || normalized.equals("UPDATE bank_interest_runs SET operation_id='legacy-bank-interest:' || account "
                        + "|| ':' || period_key WHERE operation_id IS NULL");
    }

    /**
     * Exact recovery inspection for supported migration objects. Any object
     * outside the explicitly parsed catalog remains UNKNOWN and cannot be
     * auto-recovered by the journal.
     */
    static MySqlMigrationJournal.ObjectState inspectObject(
            Connection connection, MySqlMigrationJournal.PlannedStatement planned) throws SQLException {
        String sql = planned.sql();
        Matcher trigger = TRIGGER.matcher(sql);
        if (trigger.matches()) {
            // SQLite permits a trigger to reference a column added by a later
            // migration; MySQL/MariaDB validate NEW.column when creating it.
            // This historical trigger is recreated after operation_id is added.
            if ("trg_bank_interest_runs_valid_insert".equalsIgnoreCase(trigger.group(1))
                    && !columnExists(connection, "bank_interest_runs", "operation_id")) {
                return MySqlMigrationJournal.ObjectState.PRESENT;
            }
            return triggerExistsAndMatches(connection, sql)
                    ? MySqlMigrationJournal.ObjectState.PRESENT : MySqlMigrationJournal.ObjectState.ABSENT;
        }
        Matcher drop = DROP_TRIGGER.matcher(sql);
        if (drop.matches()) {
            Matcher key = Pattern.compile("^v([0-9]+):s([0-9]+)$").matcher(planned.key());
            if (!key.matches()) throw new SQLException("Invalid journal key for trigger-drop recovery.");
            int version;
            int ordinal;
            try {
                version = Integer.parseInt(key.group(1));
                ordinal = Integer.parseInt(key.group(2));
            } catch (NumberFormatException invalid) {
                throw new SQLException("Invalid journal key for trigger-drop recovery.", invalid);
            }
            String triggerName = drop.group(1);
            if (!triggerExists(connection, triggerName)) return MySqlMigrationJournal.ObjectState.PRESENT;
            String previous = Migrations.previousMySqlTriggerDefinition(version, ordinal, triggerName);
            if (previous != null && triggerMatches(connection, previous, false)) {
                return MySqlMigrationJournal.ObjectState.ABSENT;
            }
            String next = Migrations.nextMySqlTriggerDefinition(version, ordinal, triggerName);
            if (next != null && triggerMatches(connection, next, false)) {
                return MySqlMigrationJournal.ObjectState.PRESENT;
            }
            throw new SQLException("Refusing to drop trigger '" + triggerName
                    + "' because its definition is neither the expected prior nor replacement version.");
        }
        Matcher index = INDEX.matcher(sql);
        if (index.matches()) {
            IndexDefinition definition = parseIndexDefinition(sql);
            return indexExistsAndMatches(connection, definition)
                    ? MySqlMigrationJournal.ObjectState.PRESENT : MySqlMigrationJournal.ObjectState.ABSENT;
        }
        Matcher create = CREATE_TABLE.matcher(sql);
        if (create.matches()) {
            return createTableExistsAndMatches(connection, create)
                    ? MySqlMigrationJournal.ObjectState.PRESENT : MySqlMigrationJournal.ObjectState.ABSENT;
        }
        Matcher alter = ALTER_ADD_COLUMN.matcher(sql);
        if (alter.matches()) {
            return alterColumnExistsAndMatches(connection, alter)
                    ? MySqlMigrationJournal.ObjectState.PRESENT : MySqlMigrationJournal.ObjectState.ABSENT;
        }
        return MySqlMigrationJournal.ObjectState.UNKNOWN;
    }

    /**
     * Explicitly translates the finite set of data migrations in STEPS. The
     * two historical backfills are made retry-safe because MySQL DDL/DML and
     * journal state cannot share one atomic transaction.
     */
    private static String translateDmlStatement(String sql) throws SQLException {
        String normalized = sql.replaceAll("\\s+", " ").trim();
        if (normalized.matches("(?is)^UPDATE bank_accounts SET interest_enabled=0$")) return normalized;
        if (normalized.matches("(?is)^UPDATE company_ledger SET kind='LEGACY_SALE' WHERE kind='SALE'$")) return normalized;
        if (normalized.matches("(?is)^UPDATE company_ledger SET kind='LEGACY_FEE' WHERE kind='TAX'$")) return normalized;
        if (normalized.matches("(?is)^UPDATE companies SET legacy_distributable_profit=distributable_profit,distributable_profit='0' WHERE CAST\\(distributable_profit AS NUMERIC\\)>0$")) {
            return normalized.replaceAll("(?i)CAST\\(distributable_profit AS NUMERIC\\)",
                    "CAST(distributable_profit AS DECIMAL(65,30))");
        }
        if (normalized.matches("(?is)^INSERT INTO company_inventory_ledger\\(company,product_id,ts,kind,quantity,total_cost\\) SELECT company,id,0,'CONTRIBUTION',stock,'0' FROM company_products WHERE kind='PRODUCT' AND stock>0$")) {
            return "INSERT INTO company_inventory_ledger(company,product_id,ts,kind,quantity,total_cost,operation_id) "
                    + "SELECT p.company,p.id,0,'CONTRIBUTION',p.stock,'0',CONCAT('legacy-inventory:',p.id) "
                    + "FROM company_products p WHERE p.kind='PRODUCT' AND p.stock>0 "
                    + "AND NOT EXISTS (SELECT 1 FROM company_inventory_ledger l "
                    + "WHERE l.operation_id=CONCAT('legacy-inventory:',p.id))";
        }
        if (normalized.matches("(?is)^INSERT INTO economic_operations\\(operation_id,kind,fingerprint,state,result,created,completed_at\\) SELECT 'legacy-bank-interest:' \\|\\| account \\|\\| ':' \\|\\| period_key,'LEGACY_BANK_INTEREST',printf\\('%064d',0\\),'PENDING','',MAX\\(ts,1\\),0 FROM bank_interest_runs WHERE operation_id IS NULL$")) {
            return "INSERT INTO economic_operations(operation_id,kind,fingerprint,state,result,created,completed_at) "
                    + "SELECT CONCAT('legacy-bank-interest:',account,':',period_key),'LEGACY_BANK_INTEREST',"
                    + "'0000000000000000000000000000000000000000000000000000000000000000','PENDING','',"
                    + "GREATEST(ts,1),0 FROM bank_interest_runs r WHERE r.operation_id IS NULL "
                    + "AND NOT EXISTS (SELECT 1 FROM economic_operations e WHERE e.operation_id="
                    + "CONCAT('legacy-bank-interest:',r.account,':',r.period_key))";
        }
        if (normalized.matches("(?is)^UPDATE economic_operations SET state='COMMITTED',\\s*result=\\(SELECT r.amount FROM bank_interest_runs r WHERE economic_operations.operation_id='legacy-bank-interest:' \\|\\| r.account \\|\\| ':' \\|\\| r.period_key\\),\\s*completed_at=MAX\\(created,1\\) WHERE kind='LEGACY_BANK_INTEREST' AND state='PENDING'$")) {
            return "UPDATE economic_operations SET state='COMMITTED',"
                    + "result=(SELECT r.amount FROM bank_interest_runs r WHERE economic_operations.operation_id="
                    + "CONCAT('legacy-bank-interest:',r.account,':',r.period_key)),"
                    + "completed_at=GREATEST(created,1) WHERE kind='LEGACY_BANK_INTEREST' AND state='PENDING'";
        }
        if (normalized.matches("(?is)^UPDATE bank_interest_runs SET operation_id='legacy-bank-interest:' \\|\\| account \\|\\| ':' \\|\\| period_key WHERE operation_id IS NULL$")) {
            return "UPDATE bank_interest_runs SET operation_id=CONCAT('legacy-bank-interest:',account,':',period_key) "
                    + "WHERE operation_id IS NULL";
        }
        throw new SQLException("Unrecognized or non-retry-safe MySQL/MariaDB data migration: " + sql);
    }

    private static String translateCreateTable(String source, Matcher match, String collation) throws SQLException {
        String table = match.group(2);
        List<String> definitions = splitDefinitions(match.group(3));
        List<String> translated = new java.util.ArrayList<>();
        List<String> foreignKeys = new java.util.ArrayList<>();
        List<String> checks = new java.util.ArrayList<>();
        Map<String, Integer> generatedChecks = new java.util.HashMap<>();
        for (String raw : definitions) {
            String definition = raw.trim();
            if (definition.matches("(?is)^(?:PRIMARY\\s+KEY|UNIQUE)\\b[\\s\\S]*$")) {
                translated.add(definition);
                continue;
            }
            Matcher tableForeign = TABLE_REFERENCE.matcher(definition);
            if (tableForeign.matches()) {
                String name = tableForeign.group(1);
                String column = tableForeign.group(2);
                String targetTable = tableForeign.group(3);
                String targetColumn = tableForeign.group(4);
                String delete = tableForeign.group(5);
                String update = tableForeign.group(6);
                foreignKeys.add(foreignKeyClause(table, name, column, targetTable, targetColumn, delete, update));
                continue;
            }
            if (definition.matches("(?is)^(?:CONSTRAINT\\s+\\w+\\s+)?CHECK\\b[\\s\\S]*$")) {
                throw new SQLException("Table-level CHECK constraints require an explicit MySQL mapping: " + definition);
            }
            Matcher column = COLUMN_PREFIX.matcher(definition);
            if (!column.matches()) {
                throw new SQLException("Unsupported MySQL/MariaDB table column definition: " + definition);
            }
            String columnName = column.group(1);
            String type = column.group(2);
            String options = column.group(3);
            Matcher reference = INLINE_REFERENCE.matcher(options);
            String targetTable = null, targetColumn = null, delete = null, update = null;
            if (reference.find()) {
                targetTable = reference.group(1);
                targetColumn = reference.group(2);
                delete = reference.group(3);
                update = reference.group(4);
                options = reference.replaceFirst("").trim();
            }
            String translatedColumn = translateColumnType(table, columnName, type, options);
            ColumnCheckTranslation columnCheck = translateColumnCheck(table, columnName, translatedColumn, generatedChecks);
            translated.add(columnCheck.definition());
            if (columnCheck.tableConstraint() != null) checks.add(columnCheck.tableConstraint());
            if (targetTable != null) {
                foreignKeys.add(foreignKeyClause(table, null, columnName, targetTable, targetColumn, delete, update));
            }
        }
        translated.addAll(foreignKeys);
        translated.addAll(checks);
        return "CREATE TABLE" + (match.group(1) == null ? "" : " IF NOT EXISTS") + " " + table
                + " (" + String.join(", ", translated) + ") ENGINE=InnoDB ROW_FORMAT=DYNAMIC DEFAULT CHARSET=utf8mb4 COLLATE=" + collation;
    }

    private static String translateAlterAddColumn(String source, Matcher match) throws SQLException {
        String table = match.group(1);
        String column = match.group(2);
        String type = match.group(3);
        String options = match.group(4);
        Matcher reference = INLINE_REFERENCE.matcher(options);
        String targetTable = null, targetColumn = null, delete = null, update = null;
        if (reference.find()) {
            targetTable = reference.group(1);
            targetColumn = reference.group(2);
            delete = reference.group(3);
            update = reference.group(4);
            options = reference.replaceFirst("").trim();
        }
        String translatedColumn = translateColumnType(table, column, type, options);
        ColumnCheckTranslation columnCheck = translateColumnCheck(
                table, column, translatedColumn, new java.util.HashMap<>());
        StringBuilder ddl = new StringBuilder("ALTER TABLE ").append(table)
                .append(" ADD COLUMN ").append(columnCheck.definition());
        if (columnCheck.tableConstraint() != null) {
            ddl.append(", ADD ").append(columnCheck.tableConstraint());
        }
        if (targetTable != null) {
            ddl.append(", ADD ").append(foreignKeyClause(table, null, column, targetTable,
                    targetColumn, delete, update));
        }
        return ddl.toString();
    }

    private static String translateColumnType(String table, String column, String sourceType, String options)
            throws SQLException {
        String type;
        switch (sourceType.toUpperCase(java.util.Locale.ROOT)) {
            case "INTEGER" -> type = "BIGINT";
            case "REAL" -> type = "DOUBLE";
            case "TEXT" -> type = "meta".equalsIgnoreCase(table) && "key".equalsIgnoreCase(column)
                    ? "VARCHAR(191)" : isIndexedTextColumn(table, column) ? "VARCHAR(254)" : "LONGTEXT";
            default -> throw new SQLException("Unsupported SQLite column type " + sourceType + " on " + table + "." + column);
        }
        String sqlColumn = "key".equalsIgnoreCase(column) ? "`key`" : column;
        String result = sqlColumn + " " + type + " " + options.trim();
        if (result.matches("(?is).*\\bAUTOINCREMENT\\b.*")) {
            if (!"INTEGER".equalsIgnoreCase(sourceType)
                    || !result.matches("(?is).*\\bPRIMARY\\s+KEY\\b.*")) {
                throw new SQLException("AUTO_INCREMENT requires an INTEGER PRIMARY KEY: " + table + "." + column);
            }
            result = result.replaceAll("(?i)\\bAUTOINCREMENT\\b", "AUTO_INCREMENT");
        }
        if ("LONGTEXT".equals(type)) {
            result = result.replaceAll("(?is)\\bDEFAULT\\s+('(?:''|[^'])*')", "DEFAULT ($1)");
        }
        if (result.matches("(?is).*\\bON\\s+CONFLICT\\b.*")) {
            throw new SQLException("SQLite conflict clauses are unsupported in MySQL column DDL: " + table + "." + column);
        }
        return result.trim();
    }

    private static ColumnCheckTranslation translateColumnCheck(String table, String column, String definition,
                                                                 Map<String, Integer> generatedChecks) throws SQLException {
        Matcher check = CHECK_CLAUSE.matcher(definition);
        if (!check.find()) return new ColumnCheckTranslation(definition, null);
        int open = definition.indexOf('(', check.start());
        int close = matchingParen(definition, open);
        if (close < 0) throw new SQLException("Unbalanced CHECK expression on " + table + "." + column);
        String expression = definition.substring(open + 1, close);
        String translated = translateCheckExpression(expression);
        String prefix = definition.substring(0, check.start()).trim();
        String suffix = definition.substring(close + 1).trim();
        Matcher named = NAMED_CHECK.matcher(definition);
        String name;
        if (named.find()) {
            name = named.group(1);
            prefix = prefix.replaceFirst("(?is)\\bCONSTRAINT\\s+" + Pattern.quote(name) + "\\s*$", "").trim();
        } else {
            String key = table.toLowerCase(java.util.Locale.ROOT) + "." + column.toLowerCase(java.util.Locale.ROOT);
            int number = generatedChecks.merge(key, 1, Integer::sum) - 1;
            name = table + "_" + column + "_check" + (number == 0 ? "" : number);
        }
        requireIdentifierLength(name, "CHECK constraint");
        String clause = "CONSTRAINT " + name + " CHECK (" + translated + ")";
        String columnDefinition = prefix + (suffix.isEmpty() ? "" : " " + suffix);
        return new ColumnCheckTranslation(columnDefinition, clause);
    }

    private static String foreignKeyClause(String table, String requestedName, String column,
                                           String targetTable, String targetColumn,
                                           String delete, String update) throws SQLException {
        String name = requestedName == null ? "fk_" + table + "_" + column : requestedName;
        requireIdentifierLength(name, "foreign key");
        if ("SET DEFAULT".equalsIgnoreCase(delete) || "SET DEFAULT".equalsIgnoreCase(update)) {
            throw new SQLException("MySQL/MariaDB does not provide portable SET DEFAULT foreign-key actions: " + name);
        }
        StringBuilder result = new StringBuilder("CONSTRAINT ").append(name)
                .append(" FOREIGN KEY (").append(column).append(") REFERENCES ")
                .append(targetTable).append(" (").append(targetColumn).append(")");
        if (delete != null) result.append(" ON DELETE ").append(normalize(delete));
        if (update != null) result.append(" ON UPDATE ").append(normalize(update));
        return result.toString();
    }

    private static boolean isIndexedTextColumn(String table, String column) throws SQLException {
        String key = table.toLowerCase(java.util.Locale.ROOT) + "." + column.toLowerCase(java.util.Locale.ROOT);
        for (Migrations.KeyConstraint constraint : Migrations.expectedKeyConstraints()) {
            if (constraint.table().equalsIgnoreCase(table)
                    && constraint.columns().stream().anyMatch(value -> value.equalsIgnoreCase(column))) return true;
        }
        for (Migrations.ForeignKey foreignKey : Migrations.expectedForeignKeys()) {
            if (foreignKey.table().equalsIgnoreCase(table) && foreignKey.column().equalsIgnoreCase(column)
                    || foreignKey.referencedTable().equalsIgnoreCase(table)
                    && foreignKey.referencedColumn().equalsIgnoreCase(column)) return true;
        }
        Map<String, String> indexTables = Migrations.expectedIndexTables();
        Map<String, List<String>> indexColumns = Migrations.expectedIndexColumns();
        for (Map.Entry<String, String> index : indexTables.entrySet()) {
            if (!index.getValue().equalsIgnoreCase(table)) continue;
            for (String indexedColumn : indexColumns.getOrDefault(index.getKey(), List.of())) {
                if (indexedColumn.equalsIgnoreCase(column)) return true;
            }
        }
        return false;
    }

    private static List<String> splitDefinitions(String body) throws SQLException {
        List<String> definitions = new java.util.ArrayList<>();
        StringBuilder current = new StringBuilder();
        int depth = 0;
        boolean quoted = false;
        for (int i = 0; i < body.length(); i++) {
            char ch = body.charAt(i);
            if (ch == '\'') {
                current.append(ch);
                if (quoted && i + 1 < body.length() && body.charAt(i + 1) == '\'') {
                    current.append(body.charAt(++i));
                } else {
                    quoted = !quoted;
                }
            } else if (!quoted && ch == '(') {
                depth++;
                current.append(ch);
            } else if (!quoted && ch == ')') {
                if (--depth < 0) throw new SQLException("Unbalanced table DDL parentheses.");
                current.append(ch);
            } else if (!quoted && ch == ',' && depth == 0) {
                definitions.add(current.toString().trim());
                current.setLength(0);
            } else {
                current.append(ch);
            }
        }
        if (quoted || depth != 0) throw new SQLException("Unbalanced quotes or parentheses in table DDL.");
        if (current.length() > 0) definitions.add(current.toString().trim());
        return List.copyOf(definitions);
    }

    private static int matchingParen(String sql, int open) {
        int depth = 0;
        boolean quoted = false;
        for (int i = open; i < sql.length(); i++) {
            char ch = sql.charAt(i);
            if (ch == '\'') {
                if (quoted && i + 1 < sql.length() && sql.charAt(i + 1) == '\'') i++;
                else quoted = !quoted;
            } else if (!quoted && ch == '(') {
                depth++;
            } else if (!quoted && ch == ')') {
                if (--depth == 0) return i;
            }
        }
        return -1;
    }

    private static void requireIdentifierLength(String name, String kind) throws SQLException {
        if (name == null || !name.matches("[A-Za-z_][A-Za-z0-9_]*") || name.length() > 64) {
            throw new SQLException("Invalid or overlong MySQL/MariaDB " + kind + " identifier: " + name);
        }
    }


    private record CheckContract(String name, String expression) {}

    private static boolean createTableExistsAndMatches(Connection connection, Matcher create) throws SQLException {
        String table = create.group(2).toLowerCase(java.util.Locale.ROOT);
        if (!tableExists(connection, table)) return false;
        String collation = requiredBinaryNoPadCollation(connection);
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT engine,table_collation,row_format FROM information_schema.tables "
                        + "WHERE table_schema=DATABASE() AND table_name=?")) {
            query.setString(1, table);
            try (ResultSet rs = query.executeQuery()) {
                if (!rs.next() || !"InnoDB".equalsIgnoreCase(rs.getString(1))
                        || !collation.equalsIgnoreCase(rs.getString(2)) || !"Dynamic".equalsIgnoreCase(rs.getString(3))) {
                    throw new SQLException("MySQL/MariaDB table " + table
                            + " has an unexpected engine or default collation.");
                }
            }
        }

        List<String> definitions = splitDefinitions(create.group(3));
        java.util.Set<String> requiredColumns = new java.util.HashSet<>();
        for (String definition : definitions) {
            Matcher column = COLUMN_PREFIX.matcher(definition.trim());
            if (column.matches()) {
                String name = column.group(1).toLowerCase(java.util.Locale.ROOT);
                requiredColumns.add(name);
            }
        }
        Map<String, Migrations.PostgreSqlColumnDefinition> expectedAll =
                Migrations.expectedPostgreSqlColumnDefinitions().get(table);
        if (expectedAll == null) throw new SQLException("No expected MySQL/MariaDB column catalog for " + table + ".");
        java.util.Set<String> presentColumns = new java.util.HashSet<>();
        List<String> actualColumnOrder = new java.util.ArrayList<>();
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT column_name FROM information_schema.columns "
                        + "WHERE table_schema=DATABASE() AND table_name=? ORDER BY ordinal_position")) {
            query.setString(1, table);
            try (ResultSet rs = query.executeQuery()) {
                while (rs.next()) {
                    String name = rs.getString(1).toLowerCase(java.util.Locale.ROOT);
                    presentColumns.add(name);
                    actualColumnOrder.add(name);
                }
            }
        }
        for (String actual : presentColumns) {
            if (!expectedAll.containsKey(actual)) {
                throw new SQLException("MySQL/MariaDB table " + table + " contains an unexpected column " + actual + ".");
            }
        }
        java.util.Set<String> actualColumns = new java.util.HashSet<>();
        for (Map.Entry<String, Migrations.PostgreSqlColumnDefinition> entry : expectedAll.entrySet()) {
            String name = entry.getKey().toLowerCase(java.util.Locale.ROOT);
            Migrations.PostgreSqlColumnDefinition expected = entry.getValue();
            String expectedType = mysqlTypeForCatalog(table, name, expected.type());
            if (!presentColumns.contains(name)) continue;
            try (PreparedStatement query = connection.prepareStatement(
                    "SELECT data_type,column_type,is_nullable,column_default,extra,collation_name "
                            + "FROM information_schema.columns WHERE table_schema=DATABASE() "
                            + "AND table_name=? AND column_name=?")) {
                query.setString(1, table);
                query.setString(2, name);
                try (ResultSet rs = query.executeQuery()) {
                    if (!rs.next()) throw new SQLException("Column disappeared during MySQL schema inspection: "
                            + table + "." + name + ".");
                    String actualType = rs.getString(1).toLowerCase(java.util.Locale.ROOT);
                    String actualColumnType = rs.getString(2).toLowerCase(java.util.Locale.ROOT);
                    boolean typeMatches = expectedType.startsWith("varchar(")
                            ? "varchar".equals(actualType) && expectedType.equals(actualColumnType)
                                    && !actualColumnType.contains("unsigned")
                            : expectedType.equals(actualType) && !actualColumnType.contains("unsigned");
                    boolean notNull = "NO".equalsIgnoreCase(rs.getString(3));
                    boolean identity = rs.getString(5) != null
                            && rs.getString(5).toLowerCase(java.util.Locale.ROOT).contains("auto_increment");
                    String expectedDefault = normalizeMySqlDefault(expected.defaultExpression(), expectedType);
                    String actualDefault = normalizeMySqlDefault(rs.getString(4), expectedType);
                    String extra = rs.getString(5);
                    if (actualDefault.isEmpty() && !expectedDefault.isEmpty()) {
                        // MySQL 8.0.17 can expose a TEXT expression default as NULL
                        // without consistently marking EXTRA as DEFAULT_GENERATED.
                        // SHOW CREATE TABLE is authoritative; do not gate this fallback
                        // on a version-specific EXTRA flag.
                        actualDefault = showCreateDefault(connection, table, name, expectedType);
                    }
                    if (!typeMatches || notNull != expected.notNull() || identity != expected.identity()
                            || !expectedDefault.equals(actualDefault)) {
                        throw new SQLException("MySQL/MariaDB column definition mismatch for "
                                + table + "." + name + ": expected type=" + expectedType
                                + ", notNull=" + expected.notNull() + ", identity=" + expected.identity()
                                + ", default=" + expectedDefault + "; found dataType=" + actualType
                                + ", columnType=" + actualColumnType + ", notNull=" + notNull
                                + ", identity=" + identity + ", extra=" + rs.getString(5)
                                + ", default=" + actualDefault + ".");
                    }
                    boolean textual = expectedType.startsWith("varchar(") || expectedType.endsWith("text");
                    if (textual && !collation.equalsIgnoreCase(rs.getString(6))) {
                        throw new SQLException("MySQL/MariaDB column " + table + "." + name
                                + " does not use the table's binary NO PAD collation.");
                    }
                    actualColumns.add(name);
                }
            }
        }
        if (!actualColumns.containsAll(requiredColumns)) {
            java.util.Set<String> missing = new java.util.HashSet<>(requiredColumns);
            missing.removeAll(actualColumns);
            throw new SQLException("MySQL/MariaDB table " + table + " is missing columns from its CREATE TABLE: "
                    + missing + ".");
        }
        List<String> expectedPresentOrder = expectedAll.keySet().stream()
                .map(name -> name.toLowerCase(java.util.Locale.ROOT))
                .filter(presentColumns::contains).toList();
        if (!actualColumnOrder.equals(expectedPresentOrder)) {
            throw new SQLException("MySQL/MariaDB table " + table
                    + " does not preserve the migration catalog column order.");
        }

        verifyCreateTableKeys(connection, table);
        verifyCreateTableForeignKeys(connection, table, definitions);
        verifyCreateTableChecks(connection, table, definitions);
        return true;
    }

    private static void verifyTableColumnOrder(Connection connection, String table) throws SQLException {
        Map<String, Migrations.PostgreSqlColumnDefinition> expected =
                Migrations.expectedPostgreSqlColumnDefinitions().get(table.toLowerCase(java.util.Locale.ROOT));
        if (expected == null) throw new SQLException("No column-order catalog for MySQL/MariaDB table " + table + ".");
        java.util.Set<String> actualNames = new java.util.HashSet<>();
        List<String> actualOrder = new java.util.ArrayList<>();
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT column_name FROM information_schema.columns "
                        + "WHERE table_schema=DATABASE() AND table_name=? ORDER BY ordinal_position")) {
            query.setString(1, table);
            try (ResultSet rs = query.executeQuery()) {
                while (rs.next()) {
                    String name = rs.getString(1).toLowerCase(java.util.Locale.ROOT);
                    if (!expected.containsKey(name)) {
                        throw new SQLException("MySQL/MariaDB table " + table + " contains unexpected column " + name + ".");
                    }
                    actualNames.add(name);
                    actualOrder.add(name);
                }
            }
        }
        List<String> expectedOrder = expected.keySet().stream().filter(actualNames::contains).toList();
        if (!actualOrder.equals(expectedOrder)) {
            throw new SQLException("MySQL/MariaDB table " + table + " does not preserve migration column order.");
        }
    }

    private static String mysqlTypeForCatalog(String table, String column, String sourceType) throws SQLException {
        return switch (sourceType.toLowerCase(java.util.Locale.ROOT)) {
            case "text" -> isIndexedTextColumn(table, column) ? "varchar(254)" : "longtext";
            case "bigint" -> "bigint";
            case "double precision" -> "double";
            default -> throw new SQLException("Unsupported MySQL/MariaDB catalog type for "
                    + table + "." + column + ": " + sourceType + ".");
        };
    }

    private static void verifyCreateTableKeys(Connection connection, String table) throws SQLException {
        java.util.Set<String> required = new java.util.HashSet<>();
        java.util.Set<String> allowed = new java.util.HashSet<>();
        for (Migrations.KeyConstraint key : Migrations.expectedKeyConstraints()) {
            if (key.table().equalsIgnoreCase(table)) {
                String signature = key.kind() + "|" + String.join(",", key.columns());
                required.add(signature);
                allowed.add(signature);
            }
        }
        Map<String, IndexDefinition> expectedIndexes = Migrations.expectedMySqlIndexDefinitions();
        for (IndexDefinition index : expectedIndexes.values()) {
            if (index.unique() && index.table().equalsIgnoreCase(table)) {
                allowed.add("u|" + String.join(",", index.columns()));
            }
        }
        java.util.Map<String, java.util.List<String>> actualColumns = new java.util.HashMap<>();
        java.util.Map<String, String> actualKinds = new java.util.HashMap<>();
        String query = "SELECT tc.constraint_name,tc.constraint_type,kcu.column_name "
                + "FROM information_schema.table_constraints tc JOIN information_schema.key_column_usage kcu "
                + "ON tc.constraint_schema=kcu.constraint_schema AND tc.table_name=kcu.table_name "
                + "AND tc.constraint_name=kcu.constraint_name WHERE tc.constraint_schema=DATABASE() "
                + "AND tc.table_name=? AND tc.constraint_type IN ('PRIMARY KEY','UNIQUE') "
                + "ORDER BY tc.constraint_name,kcu.ordinal_position";
        try (PreparedStatement statement = connection.prepareStatement(query)) {
            statement.setString(1, table);
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    String name = rs.getString(1);
                    String kind = "PRIMARY KEY".equalsIgnoreCase(rs.getString(2)) ? "p" : "u";
                    actualKinds.put(name, kind);
                    actualColumns.computeIfAbsent(name, ignored -> new java.util.ArrayList<>())
                            .add(rs.getString(3).toLowerCase(java.util.Locale.ROOT));
                }
            }
        }
        java.util.Set<String> actual = new java.util.HashSet<>();
        for (java.util.Map.Entry<String, java.util.List<String>> entry : actualColumns.entrySet()) {
            String signature = actualKinds.get(entry.getKey()) + "|" + String.join(",", entry.getValue());
            if (!actual.add(signature)) {
                throw new SQLException("MySQL/MariaDB contains duplicate primary/unique constraints on "
                        + table + ": " + signature + ".");
            }
        }
        if (!actual.containsAll(required) || !allowed.containsAll(actual)) {
            throw new SQLException("MySQL/MariaDB primary/unique constraints differ for table " + table
                    + ": required " + required + ", allowed " + allowed + " but found " + actual + ".");
        }
        for (IndexDefinition index : expectedIndexes.values()) {
            String signature = "u|" + String.join(",", index.columns());
            if (index.unique() && index.table().equalsIgnoreCase(table) && actual.contains(signature)
                    && !indexExistsAndMatches(connection, index)) {
                throw new SQLException("MySQL/MariaDB unique index '" + index.name()
                        + "' differs from its migration definition.");
            }
        }
    }

    private static void verifyCreateTableForeignKeys(Connection connection, String table,
                                                      List<String> definitions) throws SQLException {
        List<Migrations.ForeignKey> required = new java.util.ArrayList<>();
        for (String definition : definitions) {
            Matcher tableReference = TABLE_REFERENCE.matcher(definition.trim());
            if (tableReference.matches()) {
                required.add(new Migrations.ForeignKey(table, tableReference.group(2).toLowerCase(java.util.Locale.ROOT),
                        tableReference.group(3).toLowerCase(java.util.Locale.ROOT),
                        tableReference.group(4).toLowerCase(java.util.Locale.ROOT),
                        foreignKeyActionCode(tableReference.group(5)), foreignKeyActionCode(tableReference.group(6))));
                continue;
            }
            Matcher column = COLUMN_PREFIX.matcher(definition.trim());
            if (!column.matches()) continue;
            Matcher reference = INLINE_REFERENCE.matcher(column.group(3));
            if (reference.find()) {
                required.add(new Migrations.ForeignKey(table, column.group(1).toLowerCase(java.util.Locale.ROOT),
                        reference.group(1).toLowerCase(java.util.Locale.ROOT),
                        reference.group(2).toLowerCase(java.util.Locale.ROOT),
                        foreignKeyActionCode(reference.group(3)), foreignKeyActionCode(reference.group(4))));
            }
        }
        List<Migrations.ForeignKey> allowed = Migrations.expectedForeignKeys().stream()
                .filter(key -> key.table().equalsIgnoreCase(table)).toList();
        List<Migrations.ForeignKey> actual = new java.util.ArrayList<>();
        String query = "SELECT k.column_name,k.referenced_table_name,k.referenced_column_name,"
                + "r.delete_rule,r.update_rule FROM information_schema.key_column_usage k "
                + "JOIN information_schema.referential_constraints r "
                + "ON r.constraint_schema=k.constraint_schema AND r.table_name=k.table_name "
                + "AND r.constraint_name=k.constraint_name "
                + "WHERE k.constraint_schema=DATABASE() AND k.table_name=? "
                + "AND k.referenced_table_name IS NOT NULL";
        try (PreparedStatement statement = connection.prepareStatement(query)) {
            statement.setString(1, table);
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    Migrations.ForeignKey found = new Migrations.ForeignKey(table,
                            rs.getString(1).toLowerCase(java.util.Locale.ROOT),
                            rs.getString(2).toLowerCase(java.util.Locale.ROOT),
                            rs.getString(3).toLowerCase(java.util.Locale.ROOT),
                            foreignKeyActionCode(rs.getString(4)), foreignKeyActionCode(rs.getString(5)));
                    if (actual.stream().anyMatch(existing -> foreignKeysEquivalent(existing, found))) {
                        throw new SQLException("MySQL/MariaDB contains duplicate foreign keys on "
                                + table + "." + found.column() + ".");
                    }
                    actual.add(found);
                }
            }
        }
        for (Migrations.ForeignKey found : actual) {
            if (allowed.stream().noneMatch(key -> foreignKeysEquivalent(key, found))) {
                throw new SQLException("MySQL/MariaDB contains an unexpected foreign key on "
                        + table + "." + found.column() + ".");
            }
        }
        for (Migrations.ForeignKey expected : required) {
            if (actual.stream().noneMatch(found -> foreignKeysEquivalent(expected, found))) {
                throw new SQLException("MySQL/MariaDB is missing CREATE TABLE foreign key "
                        + table + "." + expected.column() + ".");
            }
        }
    }

    private static boolean foreignKeysEquivalent(Migrations.ForeignKey left, Migrations.ForeignKey right) {
        return left.table().equalsIgnoreCase(right.table())
                && left.column().equalsIgnoreCase(right.column())
                && left.referencedTable().equalsIgnoreCase(right.referencedTable())
                && left.referencedColumn().equalsIgnoreCase(right.referencedColumn())
                && foreignKeyActionsEquivalent(left.deleteAction(), right.deleteAction())
                && foreignKeyActionsEquivalent(left.updateAction(), right.updateAction());
    }

    private static boolean foreignKeyActionsEquivalent(String expected, String actual) {
        return expected.equals(actual) || "a".equals(expected) && "r".equals(actual)
                || "r".equals(expected) && "a".equals(actual);
    }

    private static String foreignKeyActionCode(String action) throws SQLException {
        if (action == null || "NO ACTION".equalsIgnoreCase(action)) return "a";
        return switch (normalize(action)) {
            case "RESTRICT" -> "r";
            case "CASCADE" -> "c";
            case "SET NULL" -> "n";
            case "SET DEFAULT" -> throw new SQLException("SET DEFAULT foreign keys are not supported.");
            default -> throw new SQLException("Unsupported foreign key action: " + action);
        };
    }

    private static void verifyCreateTableChecks(Connection connection, String table,
                                                List<String> definitions) throws SQLException {
        Map<String, CheckContract> required = new java.util.LinkedHashMap<>();
        Map<String, Migrations.CheckConstraint> allowed = new java.util.HashMap<>();
        for (Migrations.CheckConstraint check : Migrations.expectedCheckConstraints()) {
            if (check.table().equalsIgnoreCase(table)) allowed.put(check.name().toLowerCase(java.util.Locale.ROOT), check);
        }
        Map<String, Integer> generatedNames = new java.util.HashMap<>();
        for (String definition : definitions) {
            Matcher column = COLUMN_PREFIX.matcher(definition.trim());
            if (!column.matches()) continue;
            String name = column.group(1);
            ColumnCheckTranslation translated = translateColumnCheck(table, name, definition.trim(), generatedNames);
            if (translated.tableConstraint() == null) continue;
            Matcher named = NAMED_CHECK.matcher(translated.tableConstraint());
            if (!named.find()) throw new SQLException("Translated CHECK constraint has no stable name on " + table + "." + name);
            int open = translated.tableConstraint().indexOf('(', named.start());
            int close = matchingParen(translated.tableConstraint(), open);
            if (close < 0) throw new SQLException("Unbalanced translated CHECK on " + table + "." + name);
            required.put(named.group(1).toLowerCase(java.util.Locale.ROOT),
                    new CheckContract(named.group(1).toLowerCase(java.util.Locale.ROOT),
                            translated.tableConstraint().substring(open + 1, close)));
        }
        java.util.Set<String> actualNames = new java.util.HashSet<>();
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT constraint_name FROM information_schema.table_constraints "
                        + "WHERE constraint_schema=DATABASE() AND table_name=? AND constraint_type='CHECK'")) {
            query.setString(1, table);
            try (ResultSet rs = query.executeQuery()) {
                while (rs.next()) actualNames.add(rs.getString(1).toLowerCase(java.util.Locale.ROOT));
            }
        }
        for (String actualName : actualNames) {
            CheckContract expected = required.get(actualName);
            if (!allowed.containsKey(actualName) || expected == null
                    || !checkConstraintExistsAndMatches(connection, table, actualName, expected.expression())) {
                throw new SQLException("MySQL/MariaDB contains an unexpected or divergent CHECK constraint "
                        + table + "." + actualName + ".");
            }
        }
        if (!actualNames.containsAll(required.keySet())) {
            java.util.Set<String> missing = new java.util.HashSet<>(required.keySet());
            missing.removeAll(actualNames);
            throw new SQLException("MySQL/MariaDB is missing CREATE TABLE CHECK constraints on "
                    + table + ": " + missing + ".");
        }
    }

    private static boolean alterColumnExistsAndMatches(Connection connection, Matcher alter) throws SQLException {
        String table = alter.group(1);
        String column = alter.group(2);
        if (!columnExists(connection, table, column)) return false;
        verifyTableColumnOrder(connection, table);
        String expectedCollation = requiredBinaryNoPadCollation(connection);
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT engine,row_format,table_collation FROM information_schema.tables "
                        + "WHERE table_schema=DATABASE() AND table_name=?")) {
            query.setString(1, table);
            try (ResultSet rs = query.executeQuery()) {
                if (!rs.next() || !"InnoDB".equalsIgnoreCase(rs.getString(1))
                        || !"Dynamic".equalsIgnoreCase(rs.getString(2))
                        || !expectedCollation.equalsIgnoreCase(rs.getString(3))) {
                    throw new SQLException("MySQL/MariaDB ALTER target table " + table
                            + " violates the InnoDB binary NO PAD storage contract.");
                }
            }
        }
        String options = alter.group(4);
        Matcher reference = INLINE_REFERENCE.matcher(options);
        String targetTable = null, targetColumn = null, delete = null, update = null;
        if (reference.find()) {
            targetTable = reference.group(1);
            targetColumn = reference.group(2);
            delete = reference.group(3);
            update = reference.group(4);
            options = reference.replaceFirst("").trim();
        }
        String translated = translateColumnType(table, column, alter.group(3), options);
        ColumnCheckTranslation columnCheck = translateColumnCheck(
                table, column, translated, new java.util.HashMap<>());
        if (!columnDefinitionMatches(connection, table, column, columnCheck.definition(), java.util.Set.of())) {
            throw new SQLException("MySQL/MariaDB ALTER column definition differs for " + table + "." + column + ".");
        }
        if (targetTable != null) {
            Migrations.ForeignKey key = new Migrations.ForeignKey(table, column, targetTable, targetColumn,
                    foreignKeyActionCode(delete), foreignKeyActionCode(update));
            if (!foreignKeyExistsAndMatches(connection, key)) {
                throw new SQLException("MySQL/MariaDB ALTER foreign key is missing for " + table + "." + column + ".");
            }
        }
        if (columnCheck.tableConstraint() != null) {
            Matcher check = NAMED_CHECK.matcher(columnCheck.tableConstraint());
            if (!check.find()) throw new SQLException("MySQL/MariaDB ALTER CHECK constraint has no stable name.");
            int open = columnCheck.tableConstraint().indexOf('(', check.start());
            int close = matchingParen(columnCheck.tableConstraint(), open);
            if (close < 0 || !checkConstraintExistsAndMatches(connection, table, check.group(1),
                    columnCheck.tableConstraint().substring(open + 1, close))) {
                throw new SQLException("MySQL/MariaDB ALTER CHECK constraint is missing or differs for "
                        + table + "." + column + ".");
            }
        }
        return true;
    }

    private static boolean columnDefinitionMatches(Connection connection, String table, String column,
                                                    String translatedDefinition, java.util.Set<String> primaryColumns)
            throws SQLException {
        String[] parts = translatedDefinition.trim().split("\\s+", 3);
        if (parts.length < 2) throw new SQLException("Invalid translated column definition: " + translatedDefinition);
        String expectedType = parts[1].toLowerCase(java.util.Locale.ROOT);
        String options = parts.length == 3 ? parts[2] : "";
        boolean expectedNotNull = options.matches("(?is).*\\bNOT\\s+NULL\\b.*")
                || options.matches("(?is).*\\bPRIMARY\\s+KEY\\b.*")
                || primaryColumns.contains(column.toLowerCase(java.util.Locale.ROOT));
        boolean expectedIdentity = options.matches("(?is).*\\bAUTO_INCREMENT\\b.*");
        String expectedDefault = extractMySqlDefault(options);
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT data_type,column_type,is_nullable,column_default,extra,collation_name "
                        + "FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name=? AND column_name=?")) {
            query.setString(1, table);
            query.setString(2, column);
            try (ResultSet rs = query.executeQuery()) {
                if (!rs.next()) return false;
                String actualType = rs.getString(1).toLowerCase(java.util.Locale.ROOT);
                String actualColumnType = rs.getString(2).toLowerCase(java.util.Locale.ROOT);
                boolean actualNotNull = "NO".equalsIgnoreCase(rs.getString(3));
                String extra = rs.getString(5);
                boolean actualIdentity = extra != null
                        && extra.toLowerCase(java.util.Locale.ROOT).contains("auto_increment");
                boolean typeMatches = expectedType.startsWith("varchar(")
                        ? "varchar".equals(actualType) && expectedType.equals(actualColumnType)
                        : expectedType.equals(actualType);
                String expectedDefaultValue = normalizeMySqlDefault(expectedDefault, expectedType);
                String actualDefaultValue = normalizeMySqlDefault(rs.getString(4), expectedType);
                if (actualDefaultValue.isEmpty() && !expectedDefaultValue.isEmpty()
                        && extra != null && extra.toUpperCase(java.util.Locale.ROOT).contains("DEFAULT_GENERATED")) {
                    actualDefaultValue = showCreateDefault(connection, table, column, expectedType);
                }
                if (!typeMatches || expectedNotNull != actualNotNull || expectedIdentity != actualIdentity
                        || !expectedDefaultValue.equals(actualDefaultValue)) {
                    return false;
                }
                boolean textual = expectedType.startsWith("varchar(") || expectedType.endsWith("text");
                if (textual && !isBinaryNoPadCollation(connection, rs.getString(6))) return false;
                return true;
            }
        }
    }

    private static String extractMySqlDefault(String options) throws SQLException {
        Matcher matcher = Pattern.compile(
                "(?is)\\bDEFAULT\\s+\\(?('(?:''|[^'])*'|-?\\d+(?:\\.\\d+)?|NULL)\\)?(?=\\s|$)")
                .matcher(options);
        if (!matcher.find()) {
            if (Pattern.compile("(?i)\\bDEFAULT\\b").matcher(options).find()) {
                throw new SQLException("Unsupported MySQL/MariaDB migration default: " + options);
            }
            return null;
        }
        String value = matcher.group(1);
        if (matcher.find()) throw new SQLException("Multiple defaults in migration column: " + options);
        return value;
    }

    private static boolean isBinaryNoPadCollation(Connection connection, String collation) throws SQLException {
        if (collation == null || !collation.matches("[A-Za-z0-9_]{1,64}")
                || !collation.toLowerCase(java.util.Locale.ROOT).endsWith("_bin")) return false;
        String product = connection.getMetaData().getDatabaseProductName();
        if (product != null && product.toLowerCase(java.util.Locale.ROOT).contains("mariadb")) {
            if (!"utf8mb4_nopad_bin".equalsIgnoreCase(collation)) return false;
            try (Statement statement = connection.createStatement();
                 ResultSet rs = statement.executeQuery("SELECT "
                         + "(_utf8mb4'a ' COLLATE " + collation + ") = "
                         + "(_utf8mb4'a' COLLATE " + collation + ")")) {
                return rs.next() && rs.getInt(1) == 0;
            }
        }
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT pad_attribute FROM information_schema.collations WHERE collation_name=?")) {
            query.setString(1, collation);
            try (ResultSet rs = query.executeQuery()) {
                return rs.next() && "NO PAD".equalsIgnoreCase(rs.getString(1));
            }
        }
    }

    private static String showCreateDefault(Connection connection, String table, String column, String type)
            throws SQLException {
        String tableName = table;
        if (!tableName.matches("[A-Za-z_][A-Za-z0-9_]*")
                || !column.matches("[A-Za-z_][A-Za-z0-9_]*")) {
            throw new SQLException("Invalid identifier while inspecting MySQL/MariaDB expression default.");
        }
        try (Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery("SHOW CREATE TABLE " + tableName)) {
            if (!result.next()) return "";
            String ddl = result.getString(2);
            // The migration maps SQLite TEXT to LONGTEXT (or bounded VARCHAR for
            // indexed columns). MySQL 8.0.13+ stores expression defaults for TEXT
            // as DEFAULT_GENERATED and may return NULL from COLUMN_DEFAULT; match
            // the actual MySQL type family rather than the SQLite source type.
            String mysqlType = "text".equalsIgnoreCase(type)
                    ? "(?:TINYTEXT|TEXT|MEDIUMTEXT|LONGTEXT|VARCHAR\\s*\\(\\d+\\))"
                    : Pattern.quote(type);
            Pattern definition = Pattern.compile("(?is)(?:`" + Pattern.quote(column) + "`|\\b"
                    + Pattern.quote(column) + "\\b)\\s+" + mysqlType
                    + "\\b[^,]*?\\bDEFAULT\\s+(\\([^)]*\\)|(?:_[A-Za-z0-9]+)?'(?:''|[^'])*'|[A-Za-z0-9_]+)");
            Matcher match = definition.matcher(ddl);
            if (!match.find()) {
                throw new SQLException("Could not read MySQL/MariaDB default for " + table + "." + column
                        + " from SHOW CREATE TABLE; expected type=" + type + ", DDL=" + ddl);
            }
            return normalizeMySqlDefault(match.group(1), type);
        }
    }

    private static String normalizeMySqlDefault(String expression, String type) {
        if (expression == null || "NULL".equalsIgnoreCase(expression.trim())) return "";
        String value = expression.trim();
        if (type.startsWith("varchar(") || type.endsWith("text")) {
            while (value.length() > 1 && value.startsWith("(") && value.endsWith(")")) {
                value = value.substring(1, value.length() - 1).trim();
            }
            value = value.replaceFirst("(?i)^_utf8mb4", "");
            if (value.length() >= 2 && value.charAt(0) == '\'' && value.charAt(value.length() - 1) == '\'') {
                value = value.substring(1, value.length() - 1).replace("''", "'");
            }
            return value;
        }
        value = value.replaceAll("^'(-?\\d+(?:\\.\\d+)?)'$", "$1");
        try {
            return new java.math.BigDecimal(value).stripTrailingZeros().toPlainString();
        } catch (NumberFormatException ignored) {
            return value;
        }
    }

    private static String normalize(String value) {
        return value.replaceAll("\\s+", " ").trim().toUpperCase(java.util.Locale.ROOT);
    }
}
