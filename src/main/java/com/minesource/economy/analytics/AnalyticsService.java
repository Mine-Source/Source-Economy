package com.minesource.economy.analytics;

import com.minesource.economy.core.Alerts;
import com.minesource.economy.core.ClusterJobGuard;
import com.minesource.economy.core.SourceEconomyPlugin;
import com.minesource.economy.core.Money;
import com.minesource.economy.core.Sql;
import com.minesource.economy.core.Tx;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.logging.Level;

public final class AnalyticsService {
    private final SourceEconomyPlugin pl;

    public record Snap(long ts, String currency, BigDecimal supply, BigDecimal players, BigDecimal banks, BigDecimal companies, BigDecimal treasury, BigDecimal escrow, long txCount, BigDecimal txVolume, int accounts) {}
    public record Overview(Snap latest, BigDecimal inflationPct, BigDecimal velocity, List<BigDecimal> supplyHistory, BigDecimal topShare) {}
    public record Rank(String uuid, String name, BigDecimal value) {}
    public record AlertRow(long id, long ts, String level, String kind, String message, boolean ack) {}
    private record SnapshotRow(String currency, BigDecimal supply, BigDecimal players, BigDecimal banks,
                               BigDecimal companies, BigDecimal treasury, BigDecimal escrow,
                               BigDecimal topPlayerBalance, long txCount, BigDecimal txVolume, int accounts) {}
    private record SnapshotBatch(long timestamp, List<SnapshotRow> rows) {}

    public AnalyticsService(SourceEconomyPlugin pl) { this.pl = pl; }

    private static Snap snap(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new Snap(rs.getLong("ts"), rs.getString("currency"), Money.dec(rs.getString("supply"), BigDecimal.ZERO), Money.dec(rs.getString("players"), BigDecimal.ZERO),
                Money.dec(rs.getString("banks"), BigDecimal.ZERO), Money.dec(rs.getString("companies"), BigDecimal.ZERO), Money.dec(rs.getString("treasury"), BigDecimal.ZERO),
                Money.dec(rs.getString("escrow"), BigDecimal.ZERO), rs.getLong("tx_count"), Money.dec(rs.getString("tx_volume"), BigDecimal.ZERO), rs.getInt("accounts"));
    }

    // Heavy scans run on the bounded read pool; only compact snapshot writes and alert transitions
    // are submitted to the serialized writer.
    public void snapshot() {
        long window = Math.max(1, pl.getConfig().getLong("analytics.snapshot-minutes", 10)) * 60_000L;
        pl.db().read(tx -> {
            long now = Sql.now(tx);
            List<SnapshotRow> rows = new ArrayList<>();
            for (var currency : pl.currencies().all()) {
                Map<String, BigDecimal> byOwnerType = new HashMap<>();
                int playerAccounts = 0;
                BigDecimal topPlayer = BigDecimal.ZERO;
                for (String[] balance : Sql.list(tx,
                        "SELECT owner_type,amount FROM balances WHERE currency=?",
                        rs -> new String[]{rs.getString(1), rs.getString(2)}, currency.id())) {
                    BigDecimal amount = new BigDecimal(balance[1]);
                    byOwnerType.merge(balance[0], amount, BigDecimal::add);
                    if ("PLAYER".equals(balance[0])) {
                        playerAccounts++;
                        if (amount.compareTo(topPlayer) > 0) topPlayer = amount;
                    }
                }
                BigDecimal players = byOwnerType.getOrDefault("PLAYER", BigDecimal.ZERO);
                BigDecimal banks = byOwnerType.getOrDefault("BANK", BigDecimal.ZERO);
                BigDecimal companies = byOwnerType.getOrDefault("COMPANY", BigDecimal.ZERO);
                BigDecimal treasury = byOwnerType.getOrDefault("TREASURY", BigDecimal.ZERO);
                BigDecimal escrow = byOwnerType.getOrDefault("ESCROW", BigDecimal.ZERO);
                BigDecimal volume = BigDecimal.ZERO;
                long count = 0;
                for (String amount : Sql.list(tx,
                        "SELECT amount FROM transactions WHERE ts>? AND currency=? AND type<>'START'",
                        rs -> rs.getString(1), now - window, currency.id())) {
                    volume = volume.add(new BigDecimal(amount));
                    count++;
                }
                rows.add(new SnapshotRow(currency.id(), players.add(banks).add(companies).add(treasury).add(escrow),
                        players, banks, companies, treasury, escrow, topPlayer, count, volume, playerAccounts));
            }
            return new SnapshotBatch(now, rows);
        }).whenComplete((batch, readFailure) -> {
            if (readFailure != null) {
                pl.getLogger().log(Level.WARNING, "Analytics snapshot read failed; previous snapshot retained.", com.minesource.economy.core.Db.unwrap(readFailure));
                return;
            }
            long now = batch.timestamp();
            pl.db().txMaintenance(tx -> {
                ClusterJobGuard guard = ClusterJobGuard.acquire(tx, pl, "analytics:snapshot");
                if (guard == null) return null;
                try (guard) {
                for (SnapshotRow row : batch.rows()) {
                    Sql.execUpsert(tx,
                            "INSERT INTO analytics(ts,currency,supply,players,banks,companies,treasury,escrow,tx_count,tx_volume,accounts) VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                            "ts,currency", new String[]{"supply", "players", "banks", "companies", "treasury", "escrow", "tx_count", "tx_volume", "accounts"},
                            now, row.currency(), row.supply(), row.players(), row.banks(), row.companies(),
                            row.treasury(), row.escrow(), row.txCount(), row.txVolume(), row.accounts());
                    checkAlerts(tx, row.currency(), row.supply(), row.treasury(), row.topPlayerBalance(), now);
                }
                Sql.exec(tx, "DELETE FROM analytics WHERE ts<?", now - 90L * 86_400_000L);
                return null;
                }
            }).whenComplete((ignored, writeFailure) -> {
                if (writeFailure != null) pl.getLogger().log(Level.WARNING, "Analytics snapshot persistence failed.", com.minesource.economy.core.Db.unwrap(writeFailure));
            });
        });
    }

    private boolean recentAlert(Tx tx, String kind, long now) throws java.sql.SQLException {
        return Sql.count(tx, "SELECT COUNT(*) FROM alerts WHERE kind=? AND ts>?", kind, now - 6 * 3_600_000L) > 0;
    }

    private void checkAlerts(Tx tx, String cur, BigDecimal supply, BigDecimal treasury, BigDecimal topBal, long now) throws java.sql.SQLException {
        BigDecimal growthLimit = Money.dec(pl.getConfig().getString("analytics.alerts.supply-growth-percent", "10"), null);
        Snap old = Sql.one(tx, "SELECT * FROM analytics WHERE currency=? AND ts<=? ORDER BY ts DESC LIMIT 1", AnalyticsService::snap, cur, now - 86_400_000L);
        if (growthLimit != null && growthLimit.signum() > 0 && old != null && old.supply().signum() > 0) {
            BigDecimal growth = supply.subtract(old.supply()).multiply(BigDecimal.valueOf(100)).divide(old.supply(), 2, RoundingMode.HALF_UP);
            if (growth.compareTo(growthLimit) > 0 && !recentAlert(tx, "inflation-" + cur, now))
                Alerts.raise(tx, "WARN", "inflation-" + cur, "Masa monetaria de " + cur + " +" + growth + "% en 24h");
        }
        BigDecimal low = Money.dec(pl.getConfig().getString("analytics.alerts.treasury-low", "0"), BigDecimal.ZERO);
        if (low.signum() > 0 && treasury.compareTo(low) < 0 && !recentAlert(tx, "treasury-low-" + cur, now))
            Alerts.raise(tx, "WARN", "treasury-low-" + cur, "Tesorería de " + cur + " baja: " + Money.plain(cur, treasury));
        BigDecimal concentration = Money.dec(pl.getConfig().getString("analytics.alerts.concentration-percent", "50"), BigDecimal.ZERO);
        if (concentration.signum() > 0 && supply.signum() > 0
                && topBal.multiply(BigDecimal.valueOf(100)).divide(supply, 2, RoundingMode.HALF_UP).compareTo(concentration) > 0
                && !recentAlert(tx, "concentration-" + cur, now))
            Alerts.raise(tx, "INFO", "concentration-" + cur, "Un jugador posee más del " + concentration + "% de " + cur);
    }

    public CompletableFuture<Overview> overview(String cur) {
        return pl.db().read(tx -> {
            Snap latest = Sql.one(tx, "SELECT * FROM analytics WHERE currency=? ORDER BY ts DESC LIMIT 1", AnalyticsService::snap, cur);
            if (latest == null) return new Overview(null, BigDecimal.ZERO, BigDecimal.ZERO, new ArrayList<>(), BigDecimal.ZERO);
            Snap old = Sql.one(tx, "SELECT * FROM analytics WHERE currency=? AND ts<=? ORDER BY ts DESC LIMIT 1", AnalyticsService::snap, cur, latest.ts() - 86_400_000L);
            if (old == null) old = Sql.one(tx, "SELECT * FROM analytics WHERE currency=? ORDER BY ts ASC LIMIT 1", AnalyticsService::snap, cur);
            BigDecimal inflation = BigDecimal.ZERO;
            if (old != null && old.supply().signum() > 0)
                inflation = latest.supply().subtract(old.supply()).multiply(BigDecimal.valueOf(100)).divide(old.supply(), 2, RoundingMode.HALF_UP);
            BigDecimal volume24 = BigDecimal.ZERO;
            for (String amount : Sql.list(tx, "SELECT tx_volume FROM analytics WHERE currency=? AND ts>?",
                    rs -> rs.getString(1), cur, latest.ts() - 86_400_000L)) volume24 = volume24.add(new BigDecimal(amount));
            BigDecimal velocity = latest.supply().signum() > 0 ? volume24.divide(latest.supply(), 4, RoundingMode.HALF_UP) : BigDecimal.ZERO;
            List<BigDecimal> history = Sql.list(tx, "SELECT supply FROM analytics WHERE currency=? ORDER BY ts DESC LIMIT 30",
                    rs -> new BigDecimal(rs.getString(1)), cur);
            java.util.Collections.reverse(history);
            BigDecimal top = BigDecimal.ZERO;
            for (String amount : Sql.list(tx, "SELECT amount FROM balances WHERE owner_type='PLAYER' AND currency=?",
                    rs -> rs.getString(1), cur)) {
                BigDecimal value = new BigDecimal(amount);
                if (value.compareTo(top) > 0) top = value;
            }
            BigDecimal share = top.signum() <= 0 || latest.supply().signum() <= 0 ? BigDecimal.ZERO
                    : top.multiply(BigDecimal.valueOf(100)).divide(latest.supply(), 2, RoundingMode.HALF_UP);
            return new Overview(latest, inflation, velocity, history, share);
        });
    }

    public CompletableFuture<Map<String, String>> stats() {
        return pl.db().read(tx -> {
            long now = System.currentTimeMillis();
            Map<String, String> values = new LinkedHashMap<>();
            values.put("Jugadores registrados", String.valueOf(Sql.count(tx, "SELECT COUNT(*) FROM players")));
            values.put("Transacciones (24h)", String.valueOf(Sql.count(tx, "SELECT COUNT(*) FROM transactions WHERE ts>?", now - 86_400_000L)));
            values.put("Transacciones (total)", String.valueOf(Sql.count(tx, "SELECT COUNT(*) FROM transactions")));
            values.put("Subastas activas", String.valueOf(Sql.count(tx, "SELECT COUNT(*) FROM auctions WHERE state='ACTIVE'")));
            values.put("Subastas vendidas", String.valueOf(Sql.count(tx, "SELECT COUNT(*) FROM auctions WHERE state='SOLD'")));
            values.put("Órdenes abiertas (bazaar)", String.valueOf(Sql.count(tx, "SELECT COUNT(*) FROM bazaar_orders WHERE state='OPEN'")));
            values.put("Órdenes abiertas (bolsa)", String.valueOf(Sql.count(tx, "SELECT COUNT(*) FROM stock_orders WHERE state='OPEN'")));
            values.put("Empresas activas", String.valueOf(Sql.count(tx, "SELECT COUNT(*) FROM companies WHERE active=1")));
            values.put("Empresas en bolsa", String.valueOf(Sql.count(tx, "SELECT COUNT(*) FROM companies WHERE active=1 AND listed=1")));
            values.put("Cuentas bancarias", String.valueOf(Sql.count(tx, "SELECT COUNT(*) FROM bank_accounts")));
            values.put("Objetos pendientes en buzones", String.valueOf(Sql.count(tx, "SELECT COUNT(*) FROM pending_items")));
            values.put("Alertas sin leer", String.valueOf(Sql.count(tx, "SELECT COUNT(*) FROM alerts WHERE ack=0")));
            return values;
        });
    }

    public CompletableFuture<Map<String, BigDecimal>> volumeByType(String cur, long since) {
        return pl.db().read(tx -> {
            Map<String, BigDecimal> totals = new LinkedHashMap<>();
            for (String[] row : Sql.list(tx, "SELECT type,amount FROM transactions WHERE ts>? AND currency=?",
                    rs -> new String[]{rs.getString(1), rs.getString(2)}, since, cur))
                totals.merge(row[0], new BigDecimal(row[1]), BigDecimal::add);
            List<Map.Entry<String, BigDecimal>> entries = new ArrayList<>(totals.entrySet());
            entries.sort((a, b) -> b.getValue().compareTo(a.getValue()));
            Map<String, BigDecimal> result = new LinkedHashMap<>();
            for (int i = 0; i < Math.min(15, entries.size()); i++) result.put(entries.get(i).getKey(), entries.get(i).getValue());
            return result;
        });
    }

    private static List<Rank> top(Map<String, BigDecimal> values, java.util.function.Function<String, String> names, int limit) {
        List<Map.Entry<String, BigDecimal>> entries = new ArrayList<>(values.entrySet());
        entries.sort((a, b) -> b.getValue().compareTo(a.getValue()));
        List<Rank> result = new ArrayList<>();
        for (int i = 0; i < Math.min(limit, entries.size()); i++)
            result.add(new Rank(entries.get(i).getKey(), names.apply(entries.get(i).getKey()), entries.get(i).getValue()));
        return result;
    }

    private static Map<String, String> playerNames(Tx tx) throws java.sql.SQLException {
        Map<String, String> names = new HashMap<>();
        for (String[] row : Sql.list(tx, "SELECT uuid,name FROM players", rs -> new String[]{rs.getString(1), rs.getString(2)}))
            names.put(row[0], row[1]);
        return names;
    }

    /** Net worth includes cash, owned bank accounts and stock holdings even when cash is zero. */
    public CompletableFuture<List<Rank>> netWorth(String cur) {
        return pl.db().read(tx -> {
            Map<String, BigDecimal> worth = new HashMap<>();
            for (String[] row : Sql.list(tx, "SELECT owner_id,amount FROM balances WHERE owner_type='PLAYER' AND currency=?",
                    rs -> new String[]{rs.getString(1), rs.getString(2)}, cur))
                worth.merge(row[0], new BigDecimal(row[1]), BigDecimal::add);
            for (String[] row : Sql.list(tx,
                    "SELECT a.owner,b.amount FROM bank_accounts a JOIN balances b ON b.owner_type='BANK' AND b.owner_id=a.id AND b.currency=? WHERE a.currency=? AND a.owner IS NOT NULL",
                    rs -> new String[]{rs.getString(1), rs.getString(2)}, cur, cur))
                if (row[0] != null) worth.merge(row[0], new BigDecimal(row[1]), BigDecimal::add);
            for (String[] row : Sql.list(tx,
                    "SELECT h.owner,h.shares,c.price FROM holdings h JOIN companies c ON c.id=h.company WHERE h.shares>0 AND c.currency=?",
                    rs -> new String[]{rs.getString(1), rs.getString(2), rs.getString(3)}, cur))
                if (row[0] != null) worth.merge(row[0], new BigDecimal(row[2]).multiply(new BigDecimal(row[1])), BigDecimal::add);
            Map<String, String> names = playerNames(tx);
            return top(worth, uuid -> names.getOrDefault(uuid, uuid.length() > 8 ? uuid.substring(0, 8) : uuid), 100);
        });
    }

    public CompletableFuture<List<Rank>> topTraders(String cur, long since) {
        return pl.db().read(tx -> {
            Map<String, BigDecimal> volume = new HashMap<>();
            for (String[] row : Sql.list(tx, "SELECT from_id,to_type,to_id,from_type,amount FROM transactions WHERE ts>? AND currency=? AND type NOT IN ('START','ADMIN_GIVE','ADMIN_TAKE','ADMIN_SET','API_DEPOSIT','API_WITHDRAW','API_TRANSFER','BANK_DEPOSIT','BANK_WITHDRAW','BANK_TRANSFER','BANK_INTEREST','BANK_FEE','BANK_CLOSE','SALARY','SUBSIDY','REWARD','PROJECT','ORDER_RESERVE','ORDER_REFUND','AH_REFUND','AH_BID','TREASURY_DEPOSIT','TREASURY_PAYOUT','COMPANY_CAPITAL','COMPANY_DEPOSIT','COMPANY_WITHDRAW','COMPANY_CLOSE','INCOME','WEALTH_TAX')",
                    rs -> new String[]{rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5)}, since, cur)) {
                BigDecimal amount = new BigDecimal(row[4]);
                if ("PLAYER".equals(row[3]) && row[0] != null) volume.merge(row[0], amount, BigDecimal::add);
                if ("PLAYER".equals(row[1]) && row[2] != null) volume.merge(row[2], amount, BigDecimal::add);
            }
            Map<String, String> names = playerNames(tx);
            return top(volume, uuid -> names.getOrDefault(uuid, uuid.length() > 8 ? uuid.substring(0, 8) : uuid), 100);
        });
    }

    public CompletableFuture<List<AlertRow>> alerts() {
        return pl.db().read(tx -> Sql.list(tx, "SELECT * FROM alerts ORDER BY ack ASC,id DESC LIMIT 300",
                rs -> new AlertRow(rs.getLong("id"), rs.getLong("ts"), rs.getString("level"), rs.getString("kind"), rs.getString("message"), rs.getInt("ack") == 1)));
    }

    public CompletableFuture<Void> ack(long id) {
        return pl.db().tx(tx -> { Sql.exec(tx, "UPDATE alerts SET ack=1 WHERE id=?", id); return null; });
    }

    public CompletableFuture<Void> ackAll() {
        return pl.db().tx(tx -> { Sql.exec(tx, "UPDATE alerts SET ack=1 WHERE ack=0"); return null; });
    }
}
