package com.minesource.economy.core;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;
import org.bukkit.configuration.ConfigurationSection;

/** In-memory registry of currencies, persisted in the configured SQL backend. Unlimited currencies. */
public final class Currencies {
    private final SourceEconomyPlugin plugin;
    private volatile Map<String, Currency> map = new ConcurrentHashMap<>();
    private volatile String defaultId = "coins";

    public Currencies(SourceEconomyPlugin plugin) { this.plugin = plugin; }

    /** Startup only (blocking). Seeds from config under a shared schema-row lock. */
    public void load() throws Exception {
        List<Currency> rows = plugin.db().tx(tx -> {
            ClusterNodeStore.lockBootstrap(tx);

            boolean empty = Sql.count(tx, "SELECT COUNT(*) FROM currencies") == 0;
            if (empty) {
                String def = plugin.getConfig().getString("economy.default-currency", "coins");
                def = def == null || def.isBlank() ? "coins" : def.trim().toLowerCase(java.util.Locale.ROOT);
                List<?> list = plugin.getConfig().getMapList("economy.currencies");
                List<Currency> configured = new ArrayList<>();
                Map<String, Currency> configuredMap = new ConcurrentHashMap<>();
                for (Object o : list) {
                    if (!(o instanceof Map<?, ?> m)) continue;
                    if (m.get("id") == null) throw new IllegalArgumentException("economy.currencies contains an entry without an id");
                    String id = String.valueOf(m.get("id")).toLowerCase(java.util.Locale.ROOT);
                    String name = m.get("name") == null ? id : String.valueOf(m.get("name"));
                    String sym = m.get("symbol") == null ? "$" : String.valueOf(m.get("symbol"));
                    int dec = m.get("decimals") == null ? 2 : Integer.parseInt(String.valueOf(m.get("decimals")));
                    String sb = m.get("start-balance") == null ? "0" : String.valueOf(m.get("start-balance"));
                    boolean tr = m.get("transferable") == null || Boolean.parseBoolean(String.valueOf(m.get("transferable")));
                    Currency currency = new Currency(id, name, sym, dec, new BigDecimal(sb), tr, id.equals(def), "&e");
                    EcoException bad = validate(currency, configuredMap);
                    if (bad != null) throw new IllegalArgumentException(
                            "Invalid economy.currencies entry '" + id + "': " + bad.key());
                    if (configuredMap.putIfAbsent(id, currency) != null) {
                        throw new IllegalArgumentException("Duplicate currency id in economy.currencies: " + id);
                    }
                    configured.add(currency);
                }
                if (configured.isEmpty()) {
                    configured.add(new Currency("coins", "Monedas", "$", 2, new BigDecimal("100"), true, true, "&e"));
                } else if (!configuredMap.containsKey(def)) {
                    throw new IllegalArgumentException("economy.default-currency '" + def
                            + "' does not match any configured currency id");
                }
                for (Currency currency : configured) {
                    Sql.exec(tx, "INSERT INTO currencies(id,name,symbol,decimals,start_balance,transferable,is_default,color) "
                                    + "VALUES(?,?,?,?,?,?,?,?)",
                            currency.id(), currency.name(), currency.symbol(), currency.decimals(),
                            currency.startBalance(), currency.transferable(), currency.isDefault(), currency.color());
                }
            }

            List<Currency> persisted = Sql.list(tx, "SELECT * FROM currencies ORDER BY id", Currencies::read);
            Map<String, Currency> next = new ConcurrentHashMap<>();
            int defaults = 0;
            for (Currency currency : persisted) {
                EcoException invalid = validate(currency, next);
                if (invalid != null && !invalid.key().equals("currency-symbol-used")
                        && !invalid.key().equals("currency-name-used")) {
                    throw new java.sql.SQLException("Invalid persisted currency '" + currency.id()
                            + "': " + invalid.key());
                }
                if (invalid != null) plugin.getLogger().warning("Persisted currencies share a name or symbol ('"
                        + currency.id() + "'); existing data is kept for compatibility. New duplicates are blocked.");
                next.put(currency.id(), currency);
                if (currency.isDefault()) defaults++;
            }
            if (defaults > 1) throw new java.sql.SQLException("More than one default currency is configured");
            if (!next.isEmpty() && defaults == 0) {
                String chosen = next.keySet().stream().sorted().findFirst().orElseThrow();
                Sql.exec(tx, "UPDATE currencies SET is_default=CASE WHEN id=? THEN 1 ELSE 0 END", chosen);
                List<Currency> normalized = new ArrayList<>(persisted.size());
                for (Currency currency : persisted) {
                    normalized.add(new Currency(currency.id(), currency.name(), currency.symbol(), currency.decimals(),
                            currency.startBalance(), currency.transferable(), currency.id().equals(chosen), currency.color()));
                }
                persisted = normalized;
            }
            return persisted;
        }).get();

        Map<String, Currency> loaded = new ConcurrentHashMap<>();
        String selectedDefault = null;
        for (Currency currency : rows) {
            loaded.put(currency.id(), currency);
            if (currency.isDefault()) selectedDefault = currency.id();
        }
        map = loaded;
        defaultId = selectedDefault == null ? "coins" : selectedDefault;
    }

    /** Reloads the small currency registry after a durable cluster invalidation event. */
    public CompletableFuture<Void> reload() {
        return plugin.db().read(tx -> Sql.list(tx, "SELECT * FROM currencies ORDER BY id", Currencies::read))
                .thenAccept(rows -> {
                    Map<String, Currency> next = new ConcurrentHashMap<>();
                    int defaults = 0;
                    String nextDefault = null;
                    for (Currency currency : rows) {
                        EcoException invalid = validate(currency, next);
                        if (invalid != null && !invalid.key().equals("currency-symbol-used")
                                && !invalid.key().equals("currency-name-used")) {
                            throw new IllegalStateException("Invalid persisted currency '" + currency.id()
                                    + "': " + invalid.key());
                        }
                        if (invalid != null) plugin.getLogger().warning("Persisted currencies share a name or symbol ('"
                                + currency.id() + "'); existing data is kept for compatibility.");
                        next.put(currency.id(), currency);
                        if (currency.isDefault()) {
                            defaults++;
                            nextDefault = currency.id();
                        }
                    }
                    if (defaults > 1 || (!next.isEmpty() && defaults == 0)) {
                        throw new IllegalStateException("Currency registry has an invalid default-currency count: " + defaults);
                    }
                    map = next;
                    defaultId = nextDefault == null ? "coins" : nextDefault;
                });
    }

    private static Currency read(ResultSet rs) throws java.sql.SQLException {
        return new Currency(rs.getString("id"), rs.getString("name"), rs.getString("symbol"), rs.getInt("decimals"),
                new BigDecimal(rs.getString("start_balance") == null ? "0" : rs.getString("start_balance")),
                rs.getInt("transferable") == 1, rs.getInt("is_default") == 1, rs.getString("color"));
    }

    private static void insert(Connection c, SqlDialect dialect, Currency cur) throws java.sql.SQLException {
        String insert = "INSERT INTO currencies(id,name,symbol,decimals,start_balance,transferable,is_default,color) VALUES(?,?,?,?,?,?,?,?)";
        String sql = dialect.upsert(insert, "id",
                "name", "symbol", "decimals", "start_balance", "transferable", "is_default", "color");
        try (java.sql.PreparedStatement ps = c.prepareStatement(sql)) {
            Sql.bind(ps, new Object[]{cur.id(), cur.name(), cur.symbol(), cur.decimals(),
                    cur.startBalance(), cur.transferable(), cur.isDefault(), cur.color()});
            ps.executeUpdate();
        }
    }

    public Currency get(String id) { return id == null ? null : map.get(id.toLowerCase()); }

    public Currency getOrDefault(String id) {
        Currency c = get(id);
        return c != null ? c : def();
    }

    public Currency def() {
        Currency c = map.get(defaultId);
        if (c == null) c = new Currency("coins", "Monedas", "$", 2, BigDecimal.ZERO, true, true, "&e");
        return c;
    }

    public String defId() { return def().id(); }

    public Collection<Currency> all() { return new ArrayList<>(map.values()); }

    public boolean exists(String id) { return get(id) != null; }

    /** Create or update a currency (unlimited count). */
    /** Poka-Yoke: everything that could make a currency ambiguous or broken is rejected before it is stored. */
    private EcoException validate(Currency cur) { return validate(cur, map); }

    private EcoException validate(Currency cur, Map<String, Currency> existing) {
        if (cur.id() == null || !cur.id().matches("[a-z0-9_-]{1,24}")) return new EcoException("currency-bad-id");
        if (cur.name() == null || cur.name().isBlank() || cur.name().length() > 32) return new EcoException("currency-bad-name");
        if (cur.symbol() == null || cur.symbol().isBlank() || cur.symbol().length() > 6) return new EcoException("currency-bad-symbol");
        if (cur.decimals() < 0 || cur.decimals() > 8) return new EcoException("invalid-number");
        if (cur.startBalance() == null || cur.startBalance().signum() < 0
                || cur.startBalance().precision() - cur.startBalance().scale() > 24) return new EcoException("invalid-amount");
        for (Currency other : existing.values()) {
            if (other.id().equals(cur.id())) continue;
            if (other.symbol().equalsIgnoreCase(cur.symbol())) return new EcoException("currency-symbol-used", other.name());
            if (other.name().equalsIgnoreCase(cur.name())) return new EcoException("currency-name-used", other.name());
        }
        Currency previous = existing.get(cur.id());
        if (previous != null && previous.isDefault() && !cur.isDefault()) return new EcoException("currency-default-required");
        return null;
    }

    public CompletableFuture<Void> save(Currency cur, String actor) {
        EcoException bad = validate(cur);
        if (bad != null) return CompletableFuture.failedFuture(bad);
        return plugin.db().tx(tx -> {
            ClusterJobGuard guard = ClusterJobGuard.acquire(tx, plugin, "currencies:mutate");
            if (guard == null) throw new IllegalStateException("Currency changes are already running on another server");
            try (guard) {
            if (Sql.count(tx, "SELECT COUNT(*) FROM currencies WHERE id<>? AND " + tx.dialect().lower("symbol") + "=" + tx.dialect().lower("?"), cur.id(), cur.symbol()) > 0) {
                throw new EcoException("currency-symbol-used", cur.symbol());
            }
            if (Sql.count(tx, "SELECT COUNT(*) FROM currencies WHERE id<>? AND " + tx.dialect().lower("name") + "=" + tx.dialect().lower("?"), cur.id(), cur.name()) > 0) {
                throw new EcoException("currency-name-used", cur.name());
            }
            if (cur.isDefault()) Sql.exec(tx, "UPDATE currencies SET is_default=0");
            insert(tx.c(), tx.dialect(), cur);
            Audit.log(tx, actor, "currency.save", cur.id(), cur.name() + " " + cur.symbol() + " dec=" + cur.decimals());
            ClusterEvents.publish(tx, plugin, "CURRENCY_RELOAD", "");
            return null;
            }
        }).thenAccept(v -> {
            if (cur.isDefault()) {
                for (Currency o : new ArrayList<>(map.values())) {
                    if (!o.id().equals(cur.id()) && o.isDefault()) map.put(o.id(), new Currency(o.id(), o.name(), o.symbol(), o.decimals(), o.startBalance(), o.transferable(), false, o.color()));
                }
                defaultId = cur.id();
            }
            map.put(cur.id(), cur);
        });
    }

    /** What deleting a currency would touch. Pure read: safe to call before asking for confirmation. */
    public record Impact(long holders, BigDecimal total, long liveAuctions, long liveOrders, long configRows) {
        public boolean blocked() { return liveAuctions > 0 || liveOrders > 0; }
    }

    /** History tables keep their rows untouched (they describe what really happened). */
    private static final java.util.Set<String> HISTORY = java.util.Set.of(
            "transactions", "analytics", "trade_log", "balances", "audit",
            "auctions", "bank_interest_runs", "escrow_audit_findings");

    /** Every currency reference in Source-Economy's own schema, discovered from metadata. */
    private static List<String[]> currencyColumns(Tx tx) throws java.sql.SQLException {
        List<String[]> out = new ArrayList<>();
        java.util.Set<String> managedTables = Migrations.expectedTableNames().stream()
                .map(name -> name.toLowerCase(java.util.Locale.ROOT))
                .collect(java.util.stream.Collectors.toSet());
        java.sql.DatabaseMetaData metadata = tx.c().getMetaData();
        if (tx.dialect() == SqlDialect.SQLITE) {
            List<String> tables = Sql.list(tx,
                    "SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'",
                    rs -> rs.getString(1));
            for (String table : tables) {
                String tableKey = table.toLowerCase(java.util.Locale.ROOT);
                if (!managedTables.contains(tableKey) || HISTORY.contains(tableKey)
                        || "currencies".equals(tableKey) || "balance_locks".equals(tableKey)
                        || !table.matches("[A-Za-z0-9_]+")) continue;
                List<String> columns = Sql.list(tx, "SELECT name FROM pragma_table_info('" + table + "')", rs -> rs.getString(1));
                for (String column : columns) {
                    if ("currency".equalsIgnoreCase(column) || "cost_currency".equalsIgnoreCase(column)
                            || "res_currency".equalsIgnoreCase(column)) {
                        out.add(new String[]{table, column});
                    }
                }
            }
            return out;
        }

        String catalog = tx.c().getCatalog();
        String schema = null;
        if (tx.dialect() == SqlDialect.POSTGRESQL) {
            try {
                schema = tx.c().getSchema();
            } catch (java.sql.SQLFeatureNotSupportedException unsupported) {
                schema = "public";
            }
        }
        try (ResultSet tables = metadata.getTables(catalog, schema, null, new String[]{"TABLE"})) {
            while (tables.next()) {
                String table = tables.getString("TABLE_NAME");
                String tableSchema = tables.getString("TABLE_SCHEM");
                if (table == null || !table.matches("[A-Za-z0-9_]+")) continue;
                String tableKey = table.toLowerCase(java.util.Locale.ROOT);
                if (!managedTables.contains(tableKey) || HISTORY.contains(tableKey) || "currencies".equals(tableKey)
                        || "balance_locks".equals(tableKey) || tableSchema != null && (tableSchema.equalsIgnoreCase("information_schema")
                        || tableSchema.equalsIgnoreCase("pg_catalog")
                        || tableSchema.equalsIgnoreCase("mysql")
                        || tableSchema.equalsIgnoreCase("performance_schema")
                        || tableSchema.equalsIgnoreCase("sys"))) continue;
                try (ResultSet columns = metadata.getColumns(catalog, tableSchema == null ? schema : tableSchema, table, null)) {
                    while (columns.next()) {
                        String column = columns.getString("COLUMN_NAME");
                        if (column != null && column.matches("[A-Za-z0-9_]+")
                                && ("currency".equalsIgnoreCase(column) || "cost_currency".equalsIgnoreCase(column)
                                || "res_currency".equalsIgnoreCase(column))) {
                            out.add(new String[]{table, column});
                        }
                    }
                }
            }
        }
        return out;
    }

    private static long nonZeroBalanceCount(Tx tx, String currency) throws java.sql.SQLException {
        long count = 0;
        for (String amount : Sql.list(tx, "SELECT amount FROM balances WHERE currency=?", rs -> rs.getString(1), currency)) {
            if (Money.dec(amount, BigDecimal.ZERO).signum() != 0) count++;
        }
        return count;
    }

    private static long liveOrders(Tx tx, String id) throws java.sql.SQLException {
        long n = Sql.count(tx, "SELECT COUNT(*) FROM bazaar_orders o JOIN bazaar_products p ON p.id=o.product WHERE p.currency=? AND o.state='OPEN'", id);
        n += Sql.count(tx, "SELECT COUNT(*) FROM stock_orders o JOIN companies c ON c.id=o.product WHERE c.currency=? AND o.state='OPEN'", id);
        return n;
    }

    public CompletableFuture<Impact> impact(String id) {
        return plugin.db().tx(tx -> {
            if (get(id) == null) throw new EcoException("unknown-currency", id);
            long holders = nonZeroBalanceCount(tx, id);
            BigDecimal total = BigDecimal.ZERO;
            for (String a : Sql.list(tx, "SELECT amount FROM balances WHERE currency=?", rs -> rs.getString(1))) total = total.add(Money.dec(a, BigDecimal.ZERO));
            long auctions = Sql.count(tx, "SELECT COUNT(*) FROM auctions WHERE currency=? AND state='ACTIVE'", id);
            long config = 0;
            for (String[] tc : currencyColumns(tx)) config += Sql.count(tx, "SELECT COUNT(*) FROM " + tc[0] + " WHERE " + tc[1] + "=?", id);
            return new Impact(holders, total, auctions, liveOrders(tx, id), config);
        });
    }

    /**
     * Deletes a currency for real. Nothing is left dangling:
     * - every table that references it is re-pointed to {@code target} (the default currency when null);
     * - balances (players, banks, companies, treasury, escrow) are converted at {@code rate}
     *   (1 unit of the deleted currency = rate units of target) or discarded when rate is 0;
     * - history tables are kept as they were.
     * Live auctions and open orders block the deletion (their escrow cannot be re-priced safely).
     */
    public CompletableFuture<Impact> delete(String id, String actor, String target, BigDecimal rate) {
        final String from = id == null ? "" : id.toLowerCase();
        return plugin.db().tx(tx -> {
            ClusterJobGuard guard = ClusterJobGuard.acquire(tx, plugin, "currencies:mutate");
            if (guard == null) throw new IllegalStateException("Currency changes are already running on another server");
            try (guard) {
            Currency cur = get(from);
            if (cur == null) throw new EcoException("unknown-currency", id);
            if (from.equalsIgnoreCase(defaultId)) throw new EcoException("currency-default-delete");
            String to = target == null || target.isBlank() ? defaultId : target.toLowerCase();
            if (to.equals(from) || get(to) == null) throw new EcoException("unknown-currency", to);
            BigDecimal r = rate == null ? BigDecimal.ZERO : rate;
            if (r.signum() < 0) throw new EcoException("invalid-amount");
            long auctions = Sql.count(tx, "SELECT COUNT(*) FROM auctions WHERE currency=? AND state='ACTIVE'", from);
            long orders = liveOrders(tx, from);
            if (auctions > 0 || orders > 0) throw new EcoException("currency-has-live", auctions, orders);

            long holders = nonZeroBalanceCount(tx, from);
            BigDecimal total = BigDecimal.ZERO;
            if (r.signum() > 0) {
                List<String[]> rows = Sql.list(tx, "SELECT owner_type, owner_id, amount FROM balances WHERE currency=?", rs -> new String[]{rs.getString(1), rs.getString(2), rs.getString(3)}, from);
                for (String[] b : rows) {
                    BigDecimal amt = Money.dec(b[2], BigDecimal.ZERO);
                    total = total.add(amt);
                    if (amt.signum() <= 0) continue;
                    Ledger.add(tx, new Acct(b[0], b[1]), to, amt.multiply(r));
                }
            } else {
                for (String a : Sql.list(tx, "SELECT amount FROM balances WHERE currency=?", rs -> rs.getString(1))) total = total.add(Money.dec(a, BigDecimal.ZERO));
            }
            Sql.exec(tx, "DELETE FROM balances WHERE currency=?", from);
            // Lock rows are coordination state, not currency configuration. Re-keying
            // them can collide with target-currency locks already created by Ledger.add.
            Sql.exec(tx, "DELETE FROM balance_locks WHERE currency=?", from);
            long config = 0;
            for (String[] tc : currencyColumns(tx)) config += Sql.exec(tx, "UPDATE " + tc[0] + " SET " + tc[1] + "=? WHERE " + tc[1] + "=?", to, from);
            Sql.exec(tx, "DELETE FROM currencies WHERE id=?", from);
            Audit.log(tx, actor, "currency.delete", from, "to=" + to + " rate=" + r.toPlainString() + " holders=" + holders + " total=" + total.toPlainString() + " rows=" + config);
            ClusterEvents.publish(tx, plugin, "CURRENCY_RELOAD", "");
            ClusterEvents.publish(tx, plugin, "BALANCE_CURRENCY_INVALIDATE", from);
            final BigDecimal fTotal = total;
            final long fConfig = config;
            return new Impact(holders, fTotal, 0, 0, fConfig);
            }
        }).thenApply(im -> {
            map.remove(from);
            String suffix = ":" + from;
            Ledger.CACHE.keySet().removeIf(k -> k.endsWith(suffix));
            return im;
        });
    }

    /** Legacy entry point: discards the balances and re-points everything to the default currency. */
    public CompletableFuture<Void> delete(String id, String actor) {
        return delete(id, actor, null, BigDecimal.ZERO).thenApply(x -> null);
    }
}
