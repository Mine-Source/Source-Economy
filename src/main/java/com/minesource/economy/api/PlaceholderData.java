package com.minesource.economy.api;

import com.minesource.economy.core.SourceEconomyPlugin;
import com.minesource.economy.core.Ledger;
import com.minesource.economy.core.Money;
import com.minesource.economy.core.Sql;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

/** Snapshot of rankings, stock prices and treasury refreshed in the background so placeholders never touch the database. */
public final class PlaceholderData {
    public record Top(String name, BigDecimal amount) {}
    public record Stock(String ticker, String currency, BigDecimal price, BigDecimal prev, long volume24) {
        public BigDecimal changePct() {
            return prev == null || prev.signum() <= 0 ? BigDecimal.ZERO : price.subtract(prev).multiply(BigDecimal.valueOf(100)).divide(prev, 2, RoundingMode.HALF_UP);
        }
    }

    private final SourceEconomyPlugin pl;
    public final Map<String, List<Top>> tops = new ConcurrentHashMap<>();
    public final Map<String, Integer> ranks = new ConcurrentHashMap<>();       // cur:uuid -> rank
    public final Map<String, Stock> stocks = new ConcurrentHashMap<>();        // TICKER -> stock
    public final Map<String, BigDecimal> treasury = new ConcurrentHashMap<>();
    public volatile BigDecimal index = BigDecimal.ZERO;

    public PlaceholderData(SourceEconomyPlugin pl) { this.pl = pl; }

    public void refresh() {
        List<UUID> online = new ArrayList<>();
        for (Player p : Bukkit.getOnlinePlayers()) online.add(p.getUniqueId());
        List<String> curs = new ArrayList<>();
        pl.currencies().all().forEach(c -> curs.add(c.id()));
        Map<UUID, Map<String, BigDecimal>> bals = new HashMap<>();
        for (UUID u : online) {
            Map<String, BigDecimal> m = new HashMap<>();
            for (String c : curs) m.put(c, Ledger.cached(u, c));
            bals.put(u, m);
        }
        pl.db().tx(tx -> {
            java.util.Set<String> currentRankKeys = new java.util.HashSet<>();
            for (String currency : curs) {
                List<String[]> rows = Sql.list(tx,
                        "SELECT p.uuid,p.name,b.amount FROM balances b JOIN players p ON p.uuid=b.owner_id WHERE b.owner_type='PLAYER' AND b.currency=?",
                        rs -> new String[]{rs.getString(1), rs.getString(2), rs.getString(3)}, currency);
                rows.sort((left, right) -> new BigDecimal(right[2]).compareTo(new BigDecimal(left[2])));
                List<Top> top = new ArrayList<>(10);
                BigDecimal previous = null;
                int rank = 0;
                for (int i = 0; i < rows.size(); i++) {
                    String[] row = rows.get(i);
                    BigDecimal amount = new BigDecimal(row[2]);
                    if (previous == null || previous.compareTo(amount) != 0) rank = i + 1;
                    previous = amount;
                    if (top.size() < 10) top.add(new Top(row[1], amount));
                    UUID uuid = UUID.fromString(row[0]);
                    if (bals.containsKey(uuid)) {
                        String key = currency + ":" + uuid;
                        ranks.put(key, rank);
                        currentRankKeys.add(key);
                    }
                }
                tops.put(currency, top);
                BigDecimal tr = Ledger.bal(tx, com.minesource.economy.core.Acct.TREASURY, currency);
                treasury.put(currency, tr);
                for (UUID uuid : online) {
                    String key = currency + ":" + uuid;
                    if (!currentRankKeys.contains(key)) {
                        ranks.put(key, 1);
                        currentRankKeys.add(key);
                    }
                }
            }
            ranks.keySet().removeIf(key -> !currentRankKeys.contains(key));
            long since = System.currentTimeMillis() - 86_400_000L;
            Map<String, Long> vol = new HashMap<>();
            for (String[] r : Sql.list(tx, "SELECT company,SUM(qty) FROM stock_trades WHERE ts>? GROUP BY company", rs -> new String[]{rs.getString(1), String.valueOf(rs.getLong(2))}, since)) vol.put(r[0], Long.parseLong(r[1]));
            Map<String, Stock> fresh = new HashMap<>();
            for (String[] r : Sql.list(tx, "SELECT id,ticker,price,prev_price,currency FROM companies WHERE listed=1", rs -> new String[]{rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5)})) {
                fresh.put(r[1].toUpperCase(), new Stock(r[1].toUpperCase(), r[4], new BigDecimal(r[2]), r[3] == null ? null : new BigDecimal(r[3]), vol.getOrDefault(r[0], 0L)));
            }
            stocks.keySet().retainAll(fresh.keySet());
            stocks.putAll(fresh);
            String idx = Sql.one(tx, "SELECT value FROM meta WHERE " + tx.dialect().quoteIdentifier("key")
                    + "='stock_index_last'", rs -> rs.getString(1));
            index = Money.dec(idx, BigDecimal.valueOf(1000));
            return null;
        });
    }
}
