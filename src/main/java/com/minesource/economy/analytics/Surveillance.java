package com.minesource.economy.analytics;

import com.minesource.economy.core.Alerts;
import com.minesource.economy.core.ClusterJobGuard;
import com.minesource.economy.core.SourceEconomyPlugin;
import com.minesource.economy.core.Sql;
import com.minesource.economy.core.Money;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Level;

/** Detects stock price manipulation without running historical scans on the economic writer. */
public final class Surveillance {
    private final SourceEconomyPlugin pl;

    public Surveillance(SourceEconomyPlugin pl) { this.pl = pl; }

    private record Trade(String company, String buyer, String seller, BigDecimal price, int qty, long ts) {}
    private record Alert(String level, String kind, String message) {}
    private record ScanResult(List<Alert> alerts) {}

    public void run() {
        if (!pl.getConfig().getBoolean("analytics.manipulation.enabled", true)) return;
        int windowMin = Math.max(5, pl.getConfig().getInt("analytics.manipulation.window-minutes", 60));
        int washMin = Math.max(2, pl.getConfig().getInt("analytics.manipulation.wash-min-trades", 6));
        BigDecimal movePct = Money.dec(pl.getConfig().getString("analytics.manipulation.price-move-percent", "15"),
                BigDecimal.valueOf(15)).max(BigDecimal.ONE);
        BigDecimal dominance = Money.dec(pl.getConfig().getString("analytics.manipulation.dominance-percent", "60"),
                BigDecimal.valueOf(60)).max(BigDecimal.ONE).min(BigDecimal.valueOf(100));
        int minTrades = Math.max(3, pl.getConfig().getInt("analytics.manipulation.min-trades", 5));
        pl.db().read(tx -> {
            long now = Sql.now(tx);
            List<Trade> trades = Sql.list(tx,
                    "SELECT company,buyer,seller,price,qty,ts FROM stock_trades WHERE ts>? AND seller<>'IPO' ORDER BY ts DESC LIMIT 20000",
                    rs -> new Trade(rs.getString(1), rs.getString(2), rs.getString(3),
                            new BigDecimal(rs.getString(4)), rs.getInt(5), rs.getLong(6)),
                    now - windowMin * 60_000L);
            Collections.reverse(trades);
            Map<String, String> tickers = new HashMap<>();
            for (String[] row : Sql.list(tx, "SELECT id,ticker FROM companies", rs -> new String[]{rs.getString(1), rs.getString(2)}))
                tickers.put(row[0], row[1]);
            Map<String, String> names = new HashMap<>();
            for (String[] row : Sql.list(tx, "SELECT uuid,name FROM players", rs -> new String[]{rs.getString(1), rs.getString(2)}))
                names.put(row[0], row[1]);
            Set<String> recent = new HashSet<>(Sql.list(tx, "SELECT kind FROM alerts WHERE ts>?",
                    rs -> rs.getString(1), now - 6 * 3_600_000L));
            Map<String, List<Trade>> byCompany = new HashMap<>();
            for (Trade trade : trades) byCompany.computeIfAbsent(trade.company(), ignored -> new ArrayList<>()).add(trade);

            List<Alert> alerts = new ArrayList<>();
            for (Map.Entry<String, List<Trade>> entry : byCompany.entrySet()) {
                String ticker = tickers.getOrDefault(entry.getKey(), entry.getKey().toUpperCase(java.util.Locale.ROOT));
                washTrading(ticker, entry.getValue(), washMin, names, recent, alerts);
                priceDriven(ticker, entry.getValue(), minTrades, movePct, dominance, names, recent, alerts);
            }
            return new ScanResult(alerts);
        }).whenComplete((scan, readFailure) -> {
            if (readFailure != null) {
                pl.getLogger().log(Level.WARNING, "Stock surveillance scan failed; no alerts were changed.",
                        com.minesource.economy.core.Db.unwrap(readFailure));
                return;
            }
            if (scan.alerts().isEmpty()) return;
            pl.db().tx(tx -> {
                ClusterJobGuard guard = ClusterJobGuard.acquire(tx, pl, "analytics:surveillance");
                if (guard == null) return null;
                try (guard) {
                long alertNow = Sql.now(tx);
                for (Alert alert : scan.alerts()) {
                    if (Sql.count(tx, "SELECT COUNT(*) FROM alerts WHERE kind=? AND ts>?",
                            alert.kind(), alertNow - 6 * 3_600_000L) == 0) {
                        Alerts.raise(tx, alert.level(), alert.kind(), alert.message());
                    }
                }
                return null;
                }
            }).whenComplete((ignored, writeFailure) -> {
                if (writeFailure != null) pl.getLogger().log(Level.WARNING, "Stock surveillance alert persistence failed.",
                        com.minesource.economy.core.Db.unwrap(writeFailure));
            });
        });
    }

    private void washTrading(String ticker, List<Trade> trades, int washMin, Map<String, String> names,
                             Set<String> recent, List<Alert> alerts) {
        Map<String, long[]> pairs = new HashMap<>();
        Map<String, String[]> participants = new HashMap<>();
        for (Trade trade : trades) {
            if (trade.qty() <= 0 || trade.price().signum() <= 0 || trade.buyer() == null || trade.seller() == null) continue;
            boolean ab = trade.buyer().compareTo(trade.seller()) < 0;
            String a = ab ? trade.buyer() : trade.seller();
            String b = ab ? trade.seller() : trade.buyer();
            String key = a + "|" + b;
            long[] values = pairs.computeIfAbsent(key, ignored -> new long[3]);
            values[0]++;
            values[1] += trade.qty();
            values[2] |= ab ? 1 : 2;
            participants.putIfAbsent(key, new String[]{a, b});
        }
        for (Map.Entry<String, long[]> entry : pairs.entrySet()) {
            long[] values = entry.getValue();
            boolean roundTrip = values[2] == 3;
            if (values[0] < washMin || (!roundTrip && values[0] < washMin * 2L)) continue;
            String[] pair = participants.get(entry.getKey());
            String kind = "manip-wash-" + ticker + "-" + sh(pair[0]) + "-" + sh(pair[1]);
            if (recent.contains(kind)) continue;
            alerts.add(new Alert("WARN", kind, "Posible wash trading en " + ticker + ": "
                    + name(names, pair[0]) + " <-> " + name(names, pair[1]) + " (" + values[0] + " operaciones, "
                    + values[1] + " acciones" + (roundTrip ? ", en ambos sentidos" : "") + ")"));
        }
    }

    private void priceDriven(String ticker, List<Trade> trades, int minTrades, BigDecimal movePct, BigDecimal dominance,
                             Map<String, String> names, Set<String> recent, List<Alert> alerts) {
        List<Trade> valid = trades.stream()
                .filter(trade -> trade.qty() > 0 && trade.price().signum() > 0
                        && trade.buyer() != null && trade.seller() != null)
                .toList();
        if (valid.size() < minTrades) return;
        BigDecimal first = valid.get(0).price();
        BigDecimal last = valid.get(valid.size() - 1).price();
        if (first.signum() <= 0) return;
        BigDecimal change = last.subtract(first).multiply(BigDecimal.valueOf(100))
                .divide(first, 2, RoundingMode.HALF_UP);
        if (change.abs().compareTo(movePct) < 0) return;

        Map<String, long[]> volumeByPlayer = new HashMap<>();
        long totalBuyerVolume = 0L;
        long totalSellerVolume = 0L;
        for (Trade trade : valid) {
            volumeByPlayer.computeIfAbsent(trade.buyer(), ignored -> new long[2])[0] += trade.qty();
            volumeByPlayer.computeIfAbsent(trade.seller(), ignored -> new long[2])[1] += trade.qty();
            totalBuyerVolume += trade.qty();
            totalSellerVolume += trade.qty();
        }
        if (totalBuyerVolume <= 0 || totalSellerVolume <= 0) return;

        for (Map.Entry<String, long[]> entry : volumeByPlayer.entrySet()) {
            long[] sides = entry.getValue();
            BigDecimal buyerShare = BigDecimal.valueOf(sides[0]).multiply(BigDecimal.valueOf(100))
                    .divide(BigDecimal.valueOf(totalBuyerVolume), 2, RoundingMode.HALF_UP);
            BigDecimal sellerShare = BigDecimal.valueOf(sides[1]).multiply(BigDecimal.valueOf(100))
                    .divide(BigDecimal.valueOf(totalSellerVolume), 2, RoundingMode.HALF_UP);
            String role = null;
            BigDecimal share = null;
            if (buyerShare.compareTo(dominance) >= 0) {
                role = "comprador";
                share = buyerShare;
            }
            if (sellerShare.compareTo(dominance) >= 0 && (share == null || sellerShare.compareTo(share) > 0)) {
                role = "vendedor";
                share = sellerShare;
            }
            if (share == null) continue;
            String kind = "manip-price-" + ticker + "-" + sh(entry.getKey()) + "-" + role;
            if (recent.contains(kind)) continue;
            alerts.add(new Alert("WARN", kind, "Posible manipulación de precio en " + ticker + ": "
                    + name(names, entry.getKey()) + " concentra el " + share + "% del volumen como "
                    + role + " y el precio se movió " + (change.signum() > 0 ? "+" : "") + change + "%"));
        }
    }

    private static String name(Map<String, String> names, String uuid) {
        return names.getOrDefault(uuid, uuid.length() > 8 ? uuid.substring(0, 8) : uuid);
    }

    private static String sh(String value) { return value.length() > 8 ? value.substring(0, 8) : value; }
}
