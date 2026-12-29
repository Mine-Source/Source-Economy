package com.minesource.economy.core;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Explicit translator for the current SQLite migration catalog to PostgreSQL.
 * It accepts only the known, single-statement migration grammar; unknown SQLite
 * constructs fail closed instead of being forwarded to PostgreSQL unchanged.
 */
final class PostgreSqlMigrationDialect {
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
    private static final Pattern GLOB = Pattern.compile(
            "([A-Za-z_][A-Za-z0-9_.]*)\\s+GLOB\\s+'((?:''|[^'])*)'",
            Pattern.CASE_INSENSITIVE);
    private static final String ZERO_64 = "0000000000000000000000000000000000000000000000000000000000000000";

    private PostgreSqlMigrationDialect() {}

    static Map<String, String> collectTriggerTables(String[][] steps) throws SQLException {
        Map<String, String> tables = new HashMap<>();
        for (String[] step : steps) {
            for (String sql : step) {
                Matcher matcher = TRIGGER.matcher(sql);
                if (matcher.matches()) {
                    String previous = tables.putIfAbsent(matcher.group(1), matcher.group(4));
                    if (previous != null && !previous.equalsIgnoreCase(matcher.group(4))) {
                        throw new SQLException("Trigger name is reused on different tables: " + matcher.group(1));
                    }
                }
            }
        }
        return Map.copyOf(tables);
    }

    record TriggerDefinition(String table, String timing, String event) {}

    static Map<String, TriggerDefinition> collectTriggerDefinitions(String[][] steps) throws SQLException {
        Map<String, TriggerDefinition> definitions = new HashMap<>();
        for (String[] step : steps) {
            for (String sql : step) {
                Matcher drop = DROP_TRIGGER.matcher(sql);
                if (drop.matches()) {
                    definitions.remove(drop.group(1));
                    continue;
                }
                Matcher matcher = TRIGGER.matcher(sql);
                if (!matcher.matches()) continue;
                String name = matcher.group(1);
                boolean ifNotExists = sql.matches("(?is)^\\s*CREATE\\s+TRIGGER\\s+IF\\s+NOT\\s+EXISTS\\b[\\s\\S]*");
                if (ifNotExists && definitions.containsKey(name)) continue;
                if (definitions.containsKey(name)) {
                    throw new SQLException("Trigger is recreated without a preceding DROP TRIGGER: " + name);
                }
                definitions.put(name, new TriggerDefinition(
                        matcher.group(4),
                        matcher.group(2).replaceAll("\\s+", " ").toUpperCase(java.util.Locale.ROOT),
                        matcher.group(3).replaceAll("\\s+", " ").toUpperCase(java.util.Locale.ROOT)));
            }
        }
        return Map.copyOf(definitions);
    }

    static Map<String, String> collectTriggerFunctionBodies(String[][] steps) throws SQLException {
        Map<String, String> bodies = new HashMap<>();
        Pattern bodyPattern = Pattern.compile("(?is)\\bAS\\s+\\$\\$(.*)\\$\\$\\s*$");
        for (String[] step : steps) {
            for (String sql : step) {
                Matcher drop = DROP_TRIGGER.matcher(sql);
                if (drop.matches()) {
                    bodies.remove(drop.group(1));
                    continue;
                }
                Matcher trigger = TRIGGER.matcher(sql);
                if (!trigger.matches()) continue;
                String name = trigger.group(1);
                boolean ifNotExists = sql.matches("(?is)^\\s*CREATE\\s+TRIGGER\\s+IF\\s+NOT\\s+EXISTS\\b[\\s\\S]*");
                if (ifNotExists && bodies.containsKey(name)) continue;
                if (bodies.containsKey(name)) {
                    throw new SQLException("Trigger function is recreated without a preceding DROP TRIGGER: " + name);
                }
                List<String> translated = translateTrigger(trigger);
                Matcher body = bodyPattern.matcher(translated.get(1));
                if (!body.find()) throw new SQLException("Could not extract generated PostgreSQL trigger function body: " + name);
                bodies.put(name, body.group(1).trim());
            }
        }
        return Map.copyOf(bodies);
    }

    /** Emulates SQLite CREATE TRIGGER IF NOT EXISTS without replacing an existing trigger function. */
    static boolean skipExistingTriggerIfRequested(Connection connection, String sql) throws SQLException {
        Matcher match = TRIGGER.matcher(sql);
        if (!match.matches()) return false;
        boolean ifNotExists = sql.matches("(?is)^\\s*CREATE\\s+TRIGGER\\s+IF\\s+NOT\\s+EXISTS\\b[\\s\\S]*$");
        String name = match.group(1);
        String expectedTable = match.group(4);
        try (java.sql.PreparedStatement statement = connection.prepareStatement(
                "SELECT c.relname FROM pg_trigger t JOIN pg_class c ON c.oid=t.tgrelid "
                        + "JOIN pg_namespace n ON n.oid=c.relnamespace "
                        + "WHERE n.nspname=current_schema() AND t.tgname=? AND NOT t.tgisinternal")) {
            statement.setString(1, name);
            try (java.sql.ResultSet rs = statement.executeQuery()) {
                boolean found = false;
                while (rs.next()) {
                    found = true;
                    String actualTable = rs.getString(1);
                    if (!expectedTable.equalsIgnoreCase(actualTable)) {
                        throw new SQLException("PostgreSQL trigger '" + name + "' already exists on unexpected table '"
                                + actualTable + "'; migration expects '" + expectedTable + "'.");
                    }
                }
                if (!found) return false;
                if (ifNotExists) return true;
                throw new SQLException("PostgreSQL trigger '" + name + "' already exists but migration does not declare IF NOT EXISTS.");
            }
        }
    }

    static List<String> translate(String sql, Map<String, String> triggerTables) throws SQLException {
        Matcher trigger = TRIGGER.matcher(sql);
        if (trigger.matches()) return translateTrigger(trigger);

        Matcher drop = DROP_TRIGGER.matcher(sql);
        if (drop.matches()) {
            String name = drop.group(1);
            String table = triggerTables.get(name);
            if (table == null) throw new SQLException("Cannot resolve table for SQLite trigger drop: " + name);
            return List.of("DROP TRIGGER IF EXISTS " + name + " ON " + table);
        }

        String translated = translateExpressions(sql);
        assertPortable(translated, sql);
        return List.of(translated);
    }

    private static List<String> translateTrigger(Matcher trigger) throws SQLException {
        String name = trigger.group(1);
        String timing = trigger.group(2).replaceAll("\\s+", " ").toUpperCase(java.util.Locale.ROOT);
        String event = trigger.group(3).replaceAll("\\s+", " ").toUpperCase(java.util.Locale.ROOT);
        String table = trigger.group(4);
        String condition = trigger.group(5);
        String message = trigger.group(6).replace("''", "'");
        if (!"BEFORE".equals(timing) || "INSTEAD OF".equals(timing)) {
            throw new SQLException("Unsupported PostgreSQL trigger timing for " + name + ": " + timing);
        }
        if (event.startsWith("UPDATE OF ")) {
            String columns = event.substring("UPDATE OF ".length());
            for (String column : columns.split(",")) {
                if (!column.trim().matches("[A-Za-z_][A-Za-z0-9_]*")) {
                    throw new SQLException("Invalid UPDATE OF column in trigger " + name);
                }
            }
        }
        String function = "source_economy_fn_" + name;
        if (function.length() > 63) throw new SQLException("PostgreSQL function identifier exceeds 63 characters: " + function);
        StringBuilder body = new StringBuilder("CREATE OR REPLACE FUNCTION ").append(function)
                .append("() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN ");
        if (condition != null && !condition.isBlank()) {
            String translatedCondition = translateExpressions(condition);
            assertPortable(translatedCondition, sqlForTrigger(name));
            body.append("IF (").append(translatedCondition).append(") THEN ");
        }
        // PostgreSQL marks the whole transaction failed after RAISE EXCEPTION, unlike
        // SQLite RAISE(ABORT)'s statement boundary. Runtime transaction lambdas must let
        // this SQLException escape so Db rolls back the whole transaction; catching it and
        // continuing requires an explicit Tx savepoint rollback.
        body.append("RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = '")
                .append(message.replace("'", "''")).append("';");
        if (condition != null && !condition.isBlank()) body.append(" END IF;");
        body.append(" RETURN ").append("DELETE".equals(event) ? "OLD" : "NEW").append("; END; $$");

        String createTrigger = "CREATE TRIGGER " + name + " " + timing + " " + event
                + " ON " + table + " FOR EACH ROW EXECUTE FUNCTION " + function + "()";
        return List.of(body.toString(), createTrigger);
    }

    private static String sqlForTrigger(String name) {
        return "trigger " + name;
    }

    private static void assertPortable(String translated, String source) throws SQLException {
        if (translated.matches("(?is).*\\b(?:AUTOINCREMENT|GLOB|PRAGMA|IFNULL|RAISE\\s*\\(|sqlite_master|sqlite_sequence|last_insert_rowid\\s*\\(|changes\\s*\\(|REPLACE\\s+INTO|INSERT\\s+OR\\s+(?:ABORT|FAIL|IGNORE|REPLACE|ROLLBACK)|UPDATE\\s+OR\\s+(?:ABORT|FAIL|IGNORE|REPLACE|ROLLBACK)|DELETE\\s+OR\\s+(?:ABORT|FAIL|IGNORE|REPLACE|ROLLBACK))\\b.*")
                || translated.matches("(?is).*\\b(?:CREATE|DROP)\\s+(?:TEMP(?:ORARY)?\\s+)?TRIGGER\\b.*")
                || translated.matches("(?is).*\\bCOLLATE\\s+NOCASE\\b.*")
                || translated.matches("(?is).*\\bIS\\s+NOT\\s+(?!(?:NULL|DISTINCT\\s+FROM)\\b).*")
                || translated.matches("(?is).*\\bIS\\s+(?!NOT\\b|NULL\\b|TRUE\\b|FALSE\\b|UNKNOWN\\b|DISTINCT\\s+FROM\\b)[A-Za-z0-9_'\\\"(].*")
                || translated.matches("(?is).*\\b(?:BLOB|DATETIME|TINYINT|UNSIGNED|IIF)\\b.*")
                || translated.matches("(?is).*\\bCOLLATE\\s+(?:BINARY|RTRIM)\\b.*")
                || translated.matches("(?is).*\\bMAX\\s*\\([^)]*,.*")
                || translated.matches("(?is).*\\b(?:printf|julianday|strftime|unixepoch|randomblob|zeroblob|json_extract|json_each|group_concat)\\s*\\(.*")
                || translated.matches("(?is).*\\bWITHOUT\\s+ROWID\\b.*")) {
            throw new SQLException("Untranslated SQLite-only migration syntax remains: " + source);
        }
    }

    static String translateCheckExpression(String expression) throws SQLException {
        String translated = translateExpressions(expression);
        assertPortable(translated, expression);
        return translated;
    }

    private static String translateExpressions(String sql) throws SQLException {
        Matcher glob = GLOB.matcher(sql);
        StringBuffer globbed = new StringBuffer();
        while (glob.find()) {
            String expression = "(" + glob.group(1) + " COLLATE \"C\") ~ '" + globToRegex(glob.group(2).replace("''", "'")).replace("'", "''") + "'";
            glob.appendReplacement(globbed, Matcher.quoteReplacement(expression));
        }
        glob.appendTail(globbed);
        String translated = globbed.toString();

        translated = translated.replaceAll("(?i)\\bINTEGER\\s+PRIMARY\\s+KEY\\s+AUTOINCREMENT\\b",
                "BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY");
        translated = translated.replaceAll("(?i)\\bINTEGER\\b", "BIGINT");
        translated = translated.replaceAll("(?i)\\bREAL\\b", "DOUBLE PRECISION");
        Matcher scalarMax = Pattern.compile("(?i)\\bMAX\\s*\\(([^(),]+),\\s*([^(),]+)\\)").matcher(translated);
        StringBuffer maxTranslated = new StringBuffer();
        while (scalarMax.find()) {
            String left = scalarMax.group(1).trim();
            String right = scalarMax.group(2).trim();
            String replacement = "CASE WHEN (" + left + ") IS NULL OR (" + right
                    + ") IS NULL THEN NULL ELSE GREATEST(" + left + "," + right + ") END";
            scalarMax.appendReplacement(maxTranslated, Matcher.quoteReplacement(replacement));
        }
        scalarMax.appendTail(maxTranslated);
        translated = maxTranslated.toString();
        translated = translated.replaceAll("(?i)printf\\s*\\(\\s*'%064d'\\s*,\\s*0\\s*\\)",
                "'" + ZERO_64 + "'");
        translated = translated.replaceAll("(?i)([A-Za-z_][A-Za-z0-9_]*)\\s+COLLATE\\s+NOCASE",
                "LOWER($1 COLLATE \"C\")");
        translated = translated.replaceAll("(?i)\\bIS\\s+NOT\\s+(?!NULL\\b|DISTINCT\\s+FROM\\b)", "IS DISTINCT FROM");
        return translated;
    }

    private static String globToRegex(String glob) throws SQLException {
        StringBuilder regex = new StringBuilder("(?s)^");
        for (int i = 0; i < glob.length(); i++) {
            char ch = glob.charAt(i);
            if (ch == '*') {
                regex.append(".*");
            } else if (ch == '?') {
                regex.append('.');
            } else if (ch == '[') {
                int end = glob.indexOf(']', i + 1);
                if (end < 0) throw new SQLException("Invalid SQLite GLOB character class: " + glob);
                String characterClass = glob.substring(i + 1, end);
                if (characterClass.isEmpty()) throw new SQLException("Empty SQLite GLOB character class: " + glob);
                if (characterClass.indexOf('\\') >= 0) {
                    throw new SQLException("Escaped SQLite GLOB character classes are not supported: " + glob);
                }
                if (characterClass.charAt(0) == '^') regex.append('[').append(characterClass).append(']');
                else if (characterClass.charAt(0) == '!') {
                    throw new SQLException("SQLite GLOB negation must use '^' for this PostgreSQL migration: " + glob);
                } else regex.append('[').append(characterClass).append(']');
                i = end;
            } else {
                if ("\\\\.^$|(){}+".indexOf(ch) >= 0) regex.append('\\');
                regex.append(ch);
            }
        }
        return regex.append('$').toString();
    }
}
