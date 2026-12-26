package com.minesource.economy.core;

import java.math.BigDecimal;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Tiny JDBC helpers. Always used inside a Tx on a dedicated database worker thread. */
public final class Sql {
    private Sql() {}

    @FunctionalInterface
    public interface RowMap<T> { T map(ResultSet rs) throws SQLException; }

    static void bind(PreparedStatement ps, Object[] p) throws SQLException {
        for (int i = 0; i < p.length; i++) {
            Object o = p[i];
            int idx = i + 1;
            if (o == null) ps.setObject(idx, null);
            else if (o instanceof BigDecimal b) ps.setString(idx, b.toPlainString());
            else if (o instanceof Boolean b) ps.setInt(idx, b ? 1 : 0);
            else if (o instanceof Integer n) ps.setLong(idx, n.longValue());
            else if (o instanceof Long n) ps.setLong(idx, n);
            else if (o instanceof Double n) ps.setDouble(idx, n);
            else if (o instanceof Float n) ps.setFloat(idx, n);
            else if (o instanceof UUID u) ps.setString(idx, u.toString());
            else if (o instanceof Enum<?> e) ps.setString(idx, e.name());
            else ps.setString(idx, String.valueOf(o));
        }
    }

    public static <T> List<T> list(Tx tx, String sql, RowMap<T> m, Object... p) throws SQLException {
        try (PreparedStatement ps = tx.c().prepareStatement(sql)) {
            bind(ps, p);
            try (ResultSet rs = ps.executeQuery()) {
                List<T> out = new ArrayList<>();
                while (rs.next()) out.add(m.map(rs));
                return out;
            }
        }
    }

    public static <T> T one(Tx tx, String sql, RowMap<T> m, Object... p) throws SQLException {
        try (PreparedStatement ps = tx.c().prepareStatement(sql)) {
            bind(ps, p);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? m.map(rs) : null;
            }
        }
    }

    public static int exec(Tx tx, String sql, Object... p) throws SQLException {
        try (PreparedStatement ps = tx.c().prepareStatement(sql)) {
            bind(ps, p);
            return ps.executeUpdate();
        }
    }

    private static final Pattern SIMPLE_INSERT_VALUES = Pattern.compile(
            "(?is)^\\s*INSERT\\s+INTO\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*\\(([^()]*)\\)\\s*"
                    + "VALUES\\s*\\(([\\s\\S]*)\\)\\s*;?\\s*$");

    private record ConflictLookup(String table, List<String> columns, int[] parameterIndexes) {}

    /**
     * Executes an idempotent insert with an explicit unique-key conflict target.
     * MySQL-family engines use a plain INSERT and catch only duplicate-key error
     * 1062. They suppress it only when the reported unique index exactly matches
     * the declared conflict target and that target row exists. This avoids
     * ON DUPLICATE KEY UPDATE, which fires UPDATE triggers and changes DO NOTHING semantics.
     */
    public static int execIgnore(Tx tx, String insertSql, String conflictTarget, Object... p) throws SQLException {
        if (tx.dialect() != SqlDialect.MYSQL && tx.dialect() != SqlDialect.MARIADB) {
            return exec(tx, tx.dialect().insertIgnore(insertSql, conflictTarget), p);
        }
        ConflictLookup lookup = parseConflictLookup(insertSql, conflictTarget, p.length);
        try {
            return exec(tx, insertSql, p);
        } catch (SQLException failure) {
            // Error 1062 alone is insufficient: a different UNIQUE index may
            // have rejected this INSERT. Suppress only the declared target key.
            String violatedIndex = duplicateKeyName(failure);
            if (violatedIndex == null) throw failure;
            List<String> targetIndexes;
            try {
                targetIndexes = matchingUniqueIndexes(tx, lookup.table(), lookup.columns());
            } catch (SQLException inspectionFailure) {
                failure.addSuppressed(inspectionFailure);
                throw failure;
            }
            if (targetIndexes.stream().noneMatch(name -> name.equalsIgnoreCase(violatedIndex))) {
                throw failure;
            }
            try {
                if (conflictTargetExists(tx, lookup, p)) return 0;
            } catch (SQLException inspectionFailure) {
                failure.addSuppressed(inspectionFailure);
            }
            throw failure;
        }
    }

    private static ConflictLookup parseConflictLookup(String insertSql, String conflictTarget,
                                                        int parameterCount) throws SQLException {
        Matcher insert = SIMPLE_INSERT_VALUES.matcher(insertSql);
        if (!insert.matches()) {
            throw new SQLException("MySQL/MariaDB execIgnore requires a simple single-row INSERT ... VALUES statement.");
        }
        String table = insert.group(1);
        List<String> columns = splitSqlList(insert.group(2));
        List<String> values = splitSqlList(insert.group(3));
        if (columns.isEmpty() || columns.size() != values.size()) {
            throw new SQLException("Cannot map MySQL/MariaDB insert columns to values for conflict inspection.");
        }
        java.util.Map<String, Integer> parameterByColumn = new java.util.HashMap<>();
        int parameterIndex = 0;
        for (int i = 0; i < columns.size(); i++) {
            String column = columns.get(i).trim();
            if (column.length() >= 2
                    && (column.charAt(0) == 96 && column.charAt(column.length() - 1) == 96
                        || column.charAt(0) == 34 && column.charAt(column.length() - 1) == 34)) {
                column = column.substring(1, column.length() - 1);
            }
            if (!column.matches("[A-Za-z_][A-Za-z0-9_]*")) {
                throw new SQLException("Unsafe insert column in MySQL/MariaDB execIgnore: " + column);
            }
            String value = values.get(i).trim();
            int markers = countParameters(value);
            if ("?".equals(value)) parameterByColumn.put(column.toLowerCase(java.util.Locale.ROOT), parameterIndex);
            parameterIndex += markers;
        }
        if (parameterIndex != parameterCount) {
            throw new SQLException("MySQL/MariaDB execIgnore parameter count does not match its INSERT values.");
        }
        if (conflictTarget == null || !conflictTarget.matches(
                "[A-Za-z_][A-Za-z0-9_]*(\\s*,\\s*[A-Za-z_][A-Za-z0-9_]*)*")) {
            throw new SQLException("Invalid MySQL/MariaDB conflict target.");
        }
        List<String> targetColumns = java.util.Arrays.stream(conflictTarget.split("\\s*,\\s*"))
                .map(value -> value.toLowerCase(java.util.Locale.ROOT)).toList();
        if (new java.util.HashSet<>(targetColumns).size() != targetColumns.size()) {
            throw new SQLException("MySQL/MariaDB conflict target contains duplicate columns.");
        }
        int[] indexes = new int[targetColumns.size()];
        for (int i = 0; i < targetColumns.size(); i++) {
            Integer index = parameterByColumn.get(targetColumns.get(i));
            if (index == null) {
                throw new SQLException("MySQL/MariaDB conflict target column " + targetColumns.get(i)
                        + " must map to a direct INSERT placeholder.");
            }
            indexes[i] = index;
        }
        return new ConflictLookup(table, targetColumns, indexes);
    }

    private static List<String> matchingUniqueIndexes(Tx tx, String table, List<String> targetColumns)
            throws SQLException {
        java.util.Map<String, List<String>> indexes = new java.util.LinkedHashMap<>();
        java.util.Set<String> unsupportedIndexes = new java.util.HashSet<>();
        try (PreparedStatement query = tx.c().prepareStatement(
                "SELECT index_name,column_name,sub_part FROM information_schema.statistics "
                        + "WHERE table_schema=DATABASE() AND table_name=? AND non_unique=0 "
                        + "ORDER BY index_name,seq_in_index")) {
            query.setString(1, table);
            try (ResultSet rs = query.executeQuery()) {
                while (rs.next()) {
                    String name = rs.getString(1);
                    String column = rs.getString(2);
                    if (name == null) {
                        throw new SQLException("MySQL/MariaDB returned incomplete unique-index metadata for " + table + ".");
                    }
                    if (unsupportedIndexes.contains(name)) continue;
                    if (column == null || rs.getObject(3) != null) {
                        indexes.remove(name);
                        unsupportedIndexes.add(name);
                        continue;
                    }
                    indexes.computeIfAbsent(name, ignored -> new ArrayList<>())
                            .add(column.toLowerCase(java.util.Locale.ROOT));
                }
            }
        }
        java.util.Set<String> target = new java.util.HashSet<>(targetColumns);
        List<String> matches = new ArrayList<>();
        for (java.util.Map.Entry<String, List<String>> entry : indexes.entrySet()) {
            List<String> columns = entry.getValue();
            if (columns.size() == target.size() && new java.util.HashSet<>(columns).equals(target)) {
                matches.add(entry.getKey());
            }
        }
        return List.copyOf(matches);
    }

    private static String duplicateKeyName(SQLException failure) {
        Pattern keyPattern = Pattern.compile("(?i)\\bfor\\s+key\\s+['\\x60]?([^'\\x60]+)['\\x60]?\\s*$");
        for (SQLException current = failure; current != null; current = current.getNextException()) {
            if (current.getErrorCode() != 1062 || current.getMessage() == null) continue;
            Matcher matcher = keyPattern.matcher(current.getMessage().trim());
            if (!matcher.find()) continue;
            String name = matcher.group(1).trim();
            int separator = name.lastIndexOf('.');
            return separator >= 0 ? name.substring(separator + 1) : name;
        }
        return null;
    }

    private static List<String> splitSqlList(String source) throws SQLException {
        List<String> values = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        int depth = 0;
        char quote = 0;
        for (int i = 0; i < source.length(); i++) {
            char ch = source.charAt(i);
            if (quote != 0) {
                current.append(ch);
                if (ch == quote) {
                    if (i + 1 < source.length() && source.charAt(i + 1) == quote) {
                        current.append(source.charAt(++i));
                    } else {
                        quote = 0;
                    }
                } else if (ch == 92 && i + 1 < source.length()) {
                    current.append(source.charAt(++i));
                }
            } else if (ch == 39 || ch == 34 || ch == 96) {
                quote = ch;
                current.append(ch);
            } else if (ch == '(') {
                depth++;
                current.append(ch);
            } else if (ch == ')') {
                if (--depth < 0) throw new SQLException("Unbalanced INSERT values.");
                current.append(ch);
            } else if (ch == ',' && depth == 0) {
                values.add(current.toString().trim());
                current.setLength(0);
            } else {
                current.append(ch);
            }
        }
        if (quote != 0 || depth != 0) throw new SQLException("Unbalanced INSERT values.");
        if (current.length() > 0) values.add(current.toString().trim());
        return List.copyOf(values);
    }

    private static int countParameters(String expression) throws SQLException {
        int count = 0;
        char quote = 0;
        for (int i = 0; i < expression.length(); i++) {
            char ch = expression.charAt(i);
            if (quote != 0) {
                if (ch == quote) {
                    if (i + 1 < expression.length() && expression.charAt(i + 1) == quote) i++;
                    else quote = 0;
                } else if (ch == 92 && i + 1 < expression.length()) i++;
            } else if (ch == 39 || ch == 34 || ch == 96) quote = ch;
            else if (ch == '?') count++;
        }
        if (quote != 0) throw new SQLException("Unbalanced quoted INSERT value.");
        return count;
    }

    private static boolean conflictTargetExists(Tx tx, ConflictLookup lookup, Object[] parameters)
            throws SQLException {
        StringBuilder query = new StringBuilder("SELECT 1 FROM ").append(lookup.table()).append(" WHERE ");
        Object[] targetValues = new Object[lookup.columns().size()];
        for (int i = 0; i < lookup.columns().size(); i++) {
            if (i > 0) query.append(" AND ");
            String column = lookup.columns().get(i);
            targetValues[i] = parameters[lookup.parameterIndexes()[i]];
            // Targeted DO NOTHING does not treat NULL as a unique-key conflict.
            // Do not suppress an unrelated duplicate based on NULL-safe equality.
            if (targetValues[i] == null) return false;
            query.append((char) 96).append(column).append((char) 96).append(" <=> ?");
        }
        // A locking read is a current read in InnoDB: a prior consistent
        // read in REPEATABLE READ must not hide the row whose committed unique
        // key caused the INSERT to fail.
        query.append(" LIMIT 1 FOR UPDATE");
        try (PreparedStatement statement = tx.c().prepareStatement(query.toString())) {
            bind(statement, targetValues);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next();
            }
        }
    }

    /** Executes an upsert with explicit key and update columns, rendered for the active dialect. */
    public static int execUpsert(Tx tx, String insertSql, String conflictTarget,
                                 String[] updateColumns, Object... p) throws SQLException {
        String sql = tx.dialect().upsert(insertSql, conflictTarget, updateColumns);
        return exec(tx, sql, p);
    }

    /** Executes a counter upsert using the active SQL dialect. */
    public static int execUpsertIncrement(Tx tx, String insertSql, String conflictTarget,
                                          String[] incrementColumns, String[] updateColumns,
                                          Object... p) throws SQLException {
        String sql = tx.dialect().upsertIncrement(insertSql, conflictTarget, incrementColumns, updateColumns);
        return exec(tx, sql, p);
    }

    /**
     * Executes an INSERT and returns its generated key through JDBC.
     *
     * Do not use a vendor-specific follow-up query such as SQLite's
     * last_insert_rowid(): it is connection-local, cannot be ported to the
     * shared SQL providers, and can be made incorrect by intervening writes.
     */
    public static long insert(Tx tx, String sql, Object... p) throws SQLException {
        try (PreparedStatement ps = tx.c().prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            bind(ps, p);
            int affected = ps.executeUpdate();
            if (affected != 1) {
                throw new SQLException("Expected one inserted row but JDBC reported " + affected);
            }
            try (ResultSet keys = ps.getGeneratedKeys()) {
                if (keys != null && keys.next()) return keys.getLong(1);
            }
        }
        throw new SQLException("The JDBC provider did not return a generated key for INSERT");
    }

    /** Reads epoch milliseconds from the active database so cluster leases share one clock. */
    public static long now(Tx tx) throws SQLException {
        Long value = one(tx, "SELECT " + tx.dialect().currentTimeMillisExpression(), rs -> rs.getLong(1));
        if (value == null || value < 0) throw new SQLException("Database returned an invalid current timestamp");
        return value;
    }

    public static long count(Tx tx, String sql, Object... p) throws SQLException {
        Long v = one(tx, sql, rs -> rs.getLong(1), p);
        return v == null ? 0L : v;
    }

    public static BigDecimal dec(ResultSet rs, String col) throws SQLException {
        String s = rs.getString(col);
        if (s == null || s.isEmpty()) return null;
        try { return new BigDecimal(s); } catch (NumberFormatException e) { return null; }
    }

    public static BigDecimal decOr0(ResultSet rs, String col) throws SQLException {
        BigDecimal d = dec(rs, col);
        return d == null ? BigDecimal.ZERO : d;
    }
}
