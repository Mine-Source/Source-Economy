package com.minesource.economy.core;

import java.math.BigDecimal;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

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

    /** Executes an idempotent insert with an explicit unique-key conflict target. */
    public static int execIgnore(Tx tx, String insertSql, String conflictTarget, Object... p) throws SQLException {
        String sql = tx.dialect().insertIgnore(insertSql, conflictTarget);
        return exec(tx, sql, p);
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
