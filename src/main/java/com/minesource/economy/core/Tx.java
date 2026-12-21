package com.minesource.economy.core;

import java.math.BigDecimal;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** One database transaction. Cache updates and after-commit hooks only apply when the commit succeeds. */
public final class Tx {
    private final Connection c;
    private final Map<String, BigDecimal> cache = new HashMap<>();
    private final List<Runnable> after = new ArrayList<>();

    Tx(Connection c) { this.c = c; }

    public Connection c() { return c; }

    /** A savepoint that also remembers the balance cache and hooks, so a partial rollback leaves nothing stale behind. */
    public final class Mark {
        private final String name;
        private final Map<String, BigDecimal> cache0;
        private final int after0;
        private Mark(String name) { this.name = name; this.cache0 = new HashMap<>(cache); this.after0 = after.size(); }
    }

    /** name must be a fixed identifier (letters only). */
    public Mark savepoint(String name) throws java.sql.SQLException {
        if (!name.matches("[A-Za-z_]{1,20}")) throw new IllegalArgumentException("bad savepoint name");
        try (java.sql.Statement st = c.createStatement()) { st.execute("SAVEPOINT " + name); }
        return new Mark(name);
    }

    public void release(Mark m) throws java.sql.SQLException {
        try (java.sql.Statement st = c.createStatement()) { st.execute("RELEASE " + m.name); }
    }

    /** Undoes everything since the savepoint: rows, cached balances and after-commit hooks. */
    public void rollbackTo(Mark m) throws java.sql.SQLException {
        try (java.sql.Statement st = c.createStatement()) {
            st.execute("ROLLBACK TO " + m.name);
            st.execute("RELEASE " + m.name);
        }
        cache.clear();
        cache.putAll(m.cache0);
        while (after.size() > m.after0) after.remove(after.size() - 1);
    }

    void cache(String key, BigDecimal v) { cache.put(key, v); }

    /** Runs on the main thread once the transaction has committed. */
    public void afterCommit(Runnable r) { after.add(r); }

    void finish() {
        Ledger.CACHE.putAll(cache);
        for (Runnable r : after) {
            Tasks.sync(() -> {
                try { r.run(); }
                catch (Exception | LinkageError t) { SourceEconomyPlugin.get().getLogger().log(java.util.logging.Level.WARNING, "After-commit hook failed", t); }
            });
        }
    }
}
