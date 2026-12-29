package com.minesource.economy.stock;

import com.minesource.economy.company.CompanyModels;
import com.minesource.economy.company.CompanyModels.Company;
import com.minesource.economy.company.CompanyModels.Member;
import com.minesource.economy.company.CompanyService;
import com.minesource.economy.core.Acct;
import com.minesource.economy.core.Audit;
import com.minesource.economy.core.EcoException;
import com.minesource.economy.core.SourceEconomyPlugin;
import com.minesource.economy.core.Ledger;
import com.minesource.economy.core.Money;
import com.minesource.economy.core.Notify;
import com.minesource.economy.core.Msg;
import com.minesource.economy.core.OrderBook;
import com.minesource.economy.core.OperationStore;
import com.minesource.economy.core.OrderBook.Level;
import com.minesource.economy.core.OrderBook.Order;
import com.minesource.economy.core.OrderBook.PlaceResult;
import com.minesource.economy.core.Sql;
import com.minesource.economy.core.ClusterJobGuard;
import com.minesource.economy.core.Tx;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

public final class StockService {
    private final SourceEconomyPlugin pl;
    private final CompanyService companies;
    private final OrderBook book;

    public record Row(Company c, BigDecimal changePct, long volume24, BigDecimal bid, BigDecimal ask) {}
    public record Detail(Company c, List<BigDecimal> history, List<Level> asks, List<Level> bids, long volume24, BigDecimal changePct, BigDecimal marketCap) {}
    public record Holding(String company, String name, String ticker, int shares, BigDecimal avgCost, BigDecimal price, String currency) {}
    public record IndexInfo(BigDecimal value, BigDecimal changePct, long volume24, List<BigDecimal> history) {}

    public StockService(SourceEconomyPlugin pl, CompanyService companies) {
        this.pl = pl;
        this.companies = companies;
        BigDecimal commissionPercent = Money.dec(pl.getConfig().getString("stocks.commission-percent", "0.5"), BigDecimal.ZERO)
                .max(BigDecimal.ZERO).min(BigDecimal.valueOf(100));
        int maxOrders = Math.max(1, Math.min(1000, pl.getConfig().getInt("stocks.max-orders", 20)));
        this.book = new OrderBook("stock_orders", Acct.escrow("STOCKS"), new OrderBook.Assets() {
            @Override public void reserveSeller(Tx tx, UUID owner, String product, int qty) throws SQLException {
                int n = Sql.exec(tx, "UPDATE holdings SET shares=shares-? WHERE owner=? AND company=? AND shares>=?", qty, owner, product, qty);
                if (n != 1) throw new EcoException("not-enough-shares");
            }

            @Override public void deliver(Tx tx, UUID buyer, String product, int qty, BigDecimal price) throws SQLException { addHolding(tx, buyer.toString(), product, qty, price); }

            @Override public void refund(Tx tx, UUID owner, String product, int qty) throws SQLException { addHolding(tx, owner.toString(), product, qty, null); }

            @Override public void onFill(Tx tx, String product, UUID buyer, UUID seller, BigDecimal price, int qty) throws SQLException {
                Sql.exec(tx, "INSERT INTO stock_trades(ts,company,buyer,seller,price,qty) VALUES(?,?,?,?,?,?)", Sql.now(tx), product, buyer, seller, price, qty);
                String cur = companies.cur(product);
                Notify.to(tx, buyer, "stock-fill-buy", qty, product.toUpperCase(), Money.fmt(cur, price));
                Notify.to(tx, seller, "stock-fill-sell", qty, product.toUpperCase(), Money.fmt(cur, price));
            }
        }, companies::cur, () -> commissionPercent, () -> maxOrders, "STOCK");
    }

    public OrderBook book() { return book; }

    public String currencyFor(String company) { return companies.cur(company); }

    static void addHolding(Tx tx, String owner, String company, int qty, BigDecimal price) throws SQLException {
        if (owner == null || company == null || qty <= 0) throw new EcoException("invalid-amount");
        String[] cur = Sql.one(tx, "SELECT shares, avg_cost FROM holdings WHERE owner=? AND company=?",
                rs -> new String[]{rs.getString(1), rs.getString(2)}, owner, company);
        if (cur == null) {
            Sql.exec(tx, "INSERT INTO holdings(owner,company,shares,avg_cost) VALUES(?,?,?,?)",
                    owner, company, qty, price == null ? BigDecimal.ZERO : price);
            return;
        }
        int sh = Integer.parseInt(cur[0]);
        if (sh < 0 || sh > Integer.MAX_VALUE - qty) throw new EcoException("invalid-amount");
        BigDecimal avg = Money.dec(cur[1], BigDecimal.ZERO);
        BigDecimal nAvg = avg;
        int nextShares = sh + qty;
        if (price != null) {
            nAvg = avg.multiply(BigDecimal.valueOf(sh))
                    .add(price.multiply(BigDecimal.valueOf(qty)))
                    .divide(BigDecimal.valueOf(nextShares), 8, RoundingMode.HALF_UP);
        }
        int changed = Sql.exec(tx,
                "UPDATE holdings SET shares=?, avg_cost=? WHERE owner=? AND company=? AND shares=?",
                nextShares, nAvg, owner, company, sh);
        if (changed != 1) throw new SQLException("Share holding changed during serialized settlement.");
    }

    // ---------- reads ----------
    private BigDecimal change24(Tx tx, Company c) throws SQLException {
        BigDecimal old = Sql.one(tx, "SELECT price FROM stock_history WHERE company=? AND ts<=? ORDER BY ts DESC LIMIT 1", rs -> new BigDecimal(rs.getString(1)), c.id(), Sql.now(tx) - 86_400_000L);
        if (old == null) old = c.prevPrice();
        if (old.signum() <= 0) return BigDecimal.ZERO;
        return c.price().subtract(old).multiply(BigDecimal.valueOf(100)).divide(old, 2, RoundingMode.HALF_UP);
    }

    private long volume24(Tx tx, String company) throws SQLException {
        Long v = Sql.one(tx, "SELECT SUM(qty) FROM stock_trades WHERE company=? AND seller<>'IPO' AND ts>?", rs -> rs.getLong(1), company, Sql.now(tx) - 86_400_000L);
        return v == null ? 0 : v;
    }

    public CompletableFuture<List<Row>> listed() {
        return pl.db().read(tx -> {
            List<Row> out = new ArrayList<>();
            for (Company c : Sql.list(tx, "SELECT * FROM companies WHERE listed=1 AND active=1 ORDER BY ticker", CompanyModels::company)) {
                List<Level> a = book.levels(tx, c.id(), "SELL", 1), b = book.levels(tx, c.id(), "BUY", 1);
                out.add(new Row(c, change24(tx, c), volume24(tx, c.id()), b.isEmpty() ? null : b.get(0).price(), a.isEmpty() ? null : a.get(0).price()));
            }
            return out;
        });
    }

    public CompletableFuture<Detail> detail(String id) {
        return pl.db().read(tx -> {
            Company c = Sql.one(tx, "SELECT * FROM companies WHERE id=?", CompanyModels::company, id);
            if (c == null) throw new EcoException("company-gone");
            List<BigDecimal> h = Sql.list(tx, "SELECT price FROM stock_history WHERE company=? ORDER BY ts DESC LIMIT 24", rs -> new BigDecimal(rs.getString(1)), id);
            Collections.reverse(h);
            h.add(c.price());
            return new Detail(c, h, book.levels(tx, id, "SELL", 4), book.levels(tx, id, "BUY", 4), volume24(tx, id), change24(tx, c), c.price().multiply(BigDecimal.valueOf(c.totalShares())));
        });
    }

    public CompletableFuture<List<Holding>> portfolio(UUID u) {
        return pl.db().read(tx -> Sql.list(tx, "SELECT h.company, c.name, c.ticker, h.shares, h.avg_cost, c.price, c.currency FROM holdings h JOIN companies c ON c.id=h.company WHERE h.owner=? AND h.shares>0 ORDER BY c.ticker",
                rs -> new Holding(rs.getString(1), rs.getString(2), rs.getString(3), rs.getInt(4), Money.dec(rs.getString(5), BigDecimal.ZERO), Money.dec(rs.getString(6), BigDecimal.ZERO), rs.getString(7)), u.toString()));
    }

    public CompletableFuture<List<Order>> myOrders(UUID u) { return pl.db().read(tx -> book.orders(tx, u)); }

    public CompletableFuture<Void> cancel(Player p, long id, boolean admin) {
        return cancel(p, id, admin, UUID.randomUUID().toString());
    }

    public CompletableFuture<Void> cancel(Player p, long id, boolean admin, String operationId) {
        if (p == null) return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        boolean adminAllowed = admin && p.hasPermission("sourceeconomy.stock.admin");
        UUID u = p.getUniqueId();
        if (operationId == null || operationId.isBlank() || operationId.length() > 80) {
            return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        }
        return pl.db().tx(tx -> {
            String fingerprint = OperationStore.fingerprint("STOCK_ORDER_CANCEL", u.toString(),
                    Long.toString(id), Boolean.toString(admin));
            if (!OperationStore.begin(tx, operationId, "STOCK_ORDER_CANCEL", fingerprint)) return null;
            book.cancel(tx, id, u, adminAllowed, operationId);
            OperationStore.complete(tx, operationId, "cancelled");
            return null;
        });
    }

    public CompletableFuture<PlaceResult> place(Player p, String company, String side, BigDecimal price, int qty) {
        return place(p, company, side, price, qty, UUID.randomUUID().toString());
    }

    /** Stable operationId overload for callers that may retry an order submission. */
    public CompletableFuture<PlaceResult> place(Player p, String company, String side, BigDecimal price,
                                                int qty, String operationId) {
        UUID u = p.getUniqueId();
        String name = p.getName();
        if (operationId == null || operationId.isBlank() || operationId.length() > 80) {
            return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        }
        return pl.db().tx(tx -> {
            String fingerprint = OperationStore.fingerprint("STOCK_ORDER", u.toString(), company, side,
                    price == null ? null : price.toPlainString(), Integer.toString(qty));
            if (!OperationStore.begin(tx, operationId, "STOCK_ORDER", fingerprint)) {
                String stored = OperationStore.result(tx, operationId);
                if (stored == null) throw new EcoException("operation-incomplete");
                String[] parts = stored.split("\\|", 4);
                if (parts.length != 4) throw new EcoException("operation-incomplete");
                try {
                    return new PlaceResult(Long.parseLong(parts[0]), Integer.parseInt(parts[1]),
                            Integer.parseInt(parts[2]), new BigDecimal(parts[3]));
                } catch (NumberFormatException invalid) {
                    throw new EcoException("operation-incomplete");
                }
            }
            Company c = Sql.one(tx, tx.dialect().selectForUpdate("SELECT * FROM companies WHERE id=?"), CompanyModels::company, company);
            if (c == null || !c.active() || !c.listed()) throw new EcoException("stock-not-listed");
            PlaceResult result = book.place(tx, u, name, company, side, price, qty, price == null, operationId);
            String stored = result.orderId() + "|" + result.filled() + "|" + result.remaining() + "|" + result.money().toPlainString();
            OperationStore.complete(tx, operationId, stored);
            return result;
        });
    }

    // ---------- IPO ----------
    public CompletableFuture<BigDecimal> buyIpo(Player p, String company, int qty) {
        return buyIpo(p, company, qty, UUID.randomUUID().toString());
    }

    public CompletableFuture<BigDecimal> buyIpo(Player p, String company, int qty, String operationId) {
        if (p == null || company == null || operationId == null || operationId.isBlank() || operationId.length() > 64) {
            return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        }
        UUID u = p.getUniqueId();
        return pl.db().tx(tx -> {
            String fingerprint = OperationStore.fingerprint("STOCK_IPO_BUY", u.toString(), company, Integer.toString(qty));
            if (!OperationStore.begin(tx, operationId, "STOCK_IPO_BUY", fingerprint)) {
                String previous = OperationStore.result(tx, operationId);
                if (previous == null) throw new EcoException("operation-incomplete");
                try { return new BigDecimal(previous); }
                catch (NumberFormatException invalid) { throw new EcoException("operation-incomplete"); }
            }
            Company c = Sql.one(tx, tx.dialect().selectForUpdate("SELECT * FROM companies WHERE id=?"), CompanyModels::company, company);
            if (c == null || !c.active() || !c.listed() || c.ipoRemaining() < qty || qty <= 0) {
                throw new EcoException("ipo-unavailable");
            }
            BigDecimal cost = Money.scale(c.currency(), c.ipoPrice().multiply(BigDecimal.valueOf(qty)));
            Ledger.transferLinked(tx, Acct.player(u), Acct.company(company), c.currency(), cost,
                    "IPO", c.ticker() + " x" + qty, operationId);
            addHolding(tx, u.toString(), company, qty, c.ipoPrice());
            int remaining = Sql.exec(tx,
                    "UPDATE companies SET ipo_remaining=ipo_remaining-? "
                            + "WHERE id=? AND active=1 AND listed=1 AND ipo_remaining>=?",
                    qty, company, qty);
            if (remaining != 1) throw new EcoException("ipo-unavailable");
            Sql.exec(tx, "INSERT INTO stock_trades(ts,company,buyer,seller,price,qty,operation_id) VALUES(?,?,?,?,?,?,?)",
                    Sql.now(tx), company, u, "IPO", c.ipoPrice(), qty, operationId);
            Sql.exec(tx, "INSERT INTO company_ledger(company,ts,kind,amount,note) VALUES(?,?,'INVEST',?,?)",
                    company, Sql.now(tx), cost, "IPO " + qty + " acciones");
            OperationStore.complete(tx, operationId, cost.toPlainString());
            return cost;
        });
    }

    public CompletableFuture<Void> setIpo(Player p, String company, int shares, BigDecimal price, boolean admin) {
        return setIpo(p, company, shares, price, admin, UUID.randomUUID().toString());
    }

    public CompletableFuture<Void> setIpo(Player p, String company, int shares, BigDecimal price,
                                          boolean admin, String operationId) {
        if (p == null || company == null || operationId == null || operationId.isBlank()
                || operationId.length() > 64) {
            return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        }
        boolean adminAllowed = admin && p.hasPermission("sourceeconomy.stock.admin");
        UUID u = p.getUniqueId();
        String actor = p.getName();
        return pl.db().tx(tx -> {
            String fingerprint = OperationStore.fingerprint("STOCK_IPO_SET", u.toString(), company,
                    Integer.toString(shares), price == null ? null : price.stripTrailingZeros().toPlainString(),
                    Boolean.toString(adminAllowed));
            if (!OperationStore.begin(tx, operationId, "STOCK_IPO_SET", fingerprint)) {
                if (OperationStore.result(tx, operationId) == null) throw new EcoException("operation-incomplete");
                return null;
            }
            Company c = Sql.one(tx, tx.dialect().selectForUpdate("SELECT * FROM companies WHERE id=?"), CompanyModels::company, company);
            if (c == null || !c.active()) throw new EcoException("company-gone");
            Member m = Sql.one(tx, "SELECT * FROM company_members WHERE company=? AND uuid=?", CompanyModels::member,
                    company, u.toString());
            boolean ceo = m != null && m.role().equals("CEO") && c.ceo().equals(u.toString());
            if (!ceo && !adminAllowed) throw new EcoException("no-permission");
            if (shares <= 0 || price == null || price.signum() <= 0 || c.totalShares() <= 0
                    || c.ipoRemaining() < 0 || c.ipoRemaining() > c.totalShares()
                    || c.ipoRemaining() > Integer.MAX_VALUE - shares
                    || ceo && (shares > c.totalShares() || c.ipoRemaining() > c.totalShares() - shares)) {
                throw new EcoException("invalid-amount");
            }
            BigDecimal scaledPrice = Money.scale(c.currency(), price);
            if (scaledPrice.signum() <= 0) throw new EcoException("invalid-amount");
            if (ceo) {
                int n = Sql.exec(tx,
                        "UPDATE holdings SET shares=shares-? WHERE owner=? AND company=? AND shares>=?",
                        shares, u, company, shares);
                if (n != 1) throw new EcoException("not-enough-shares");
            } else if (adminAllowed) {
                if (c.totalShares() <= 0 || c.totalShares() > Integer.MAX_VALUE - shares) {
                    throw new EcoException("invalid-amount");
                }
                int n = Sql.exec(tx,
                        "UPDATE companies SET total_shares=total_shares+? WHERE id=? AND active=1 AND total_shares<=?",
                        shares, company, Integer.MAX_VALUE - shares);
                if (n != 1) throw new EcoException("invalid-amount");
            } else {
                throw new EcoException("no-permission");
            }
            int maxRemaining = ceo ? c.totalShares() - shares : Integer.MAX_VALUE - shares;
            int listed = Sql.exec(tx,
                    "UPDATE companies SET ipo_remaining=ipo_remaining+?, ipo_price=?, listed=1 "
                            + "WHERE id=? AND active=1 AND ipo_remaining<=?",
                    shares, scaledPrice, company, maxRemaining);
            if (listed != 1) throw new EcoException("invalid-amount");
            Audit.log(tx, actor, "stock.ipo", company, shares + "@" + scaledPrice.toPlainString());
            OperationStore.complete(tx, operationId, "listed");
            return null;
        });
    }

    public CompletableFuture<Void> setListed(Player p, String company, boolean listed, boolean admin) {
        if (p == null) return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        boolean adminAllowed = admin && p.hasPermission("sourceeconomy.stock.admin");
        UUID u = p.getUniqueId();
        String cancellationPrefix = "stock-delist:" + UUID.randomUUID();
        return pl.db().tx(tx -> {
            Company c = Sql.one(tx, tx.dialect().selectForUpdate("SELECT * FROM companies WHERE id=?"), CompanyModels::company, company);
            if (c == null || !c.active()) throw new EcoException("company-gone");
            if (!adminAllowed && !c.ceo().equals(u.toString())) throw new EcoException("no-permission");
            if (!listed) {
                // Delisting must release every resting order's escrow or reserved shares atomically.
                List<Long> openOrders = Sql.list(tx,
                        "SELECT id FROM stock_orders WHERE product=? AND state='OPEN' ORDER BY id",
                        rs -> rs.getLong(1), company);
                for (long orderId : openOrders) {
                    book.cancel(tx, orderId, u, true, cancellationPrefix + ":" + orderId);
                }
            }
            int changed = Sql.exec(tx, "UPDATE companies SET listed=? WHERE id=? AND active=1", listed, company);
            if (changed != 1) throw new EcoException("company-gone");
            return null;
        });
    }

    // ---------- periodic ----------
    /**
     * Marks listed companies from executed secondary-market trades only.
     * Resting orders affect displayed depth, never the market quote.
     */
    public void tick() {
        int windowMinutes = Math.max(1, pl.getConfig().getInt("stocks.price-window-minutes", 60));
        int maxTrades = Math.max(10, Math.min(5000, pl.getConfig().getInt("stocks.price-max-trades", 500)));
        BigDecimal smoothing = Money.dec(pl.getConfig().getString("stocks.price-smoothing", "0.35"),
                new BigDecimal("0.35")).max(BigDecimal.ZERO).min(BigDecimal.ONE);
        BigDecimal maxStep = Money.dec(pl.getConfig().getString("stocks.max-step", "0.05"),
                new BigDecimal("0.05")).max(BigDecimal.ZERO).min(BigDecimal.ONE);
        BigDecimal maxMult = Money.dec(pl.getConfig().getString("stocks.max-price-multiplier", "100"),
                BigDecimal.valueOf(100)).max(BigDecimal.ONE);
        pl.db().tx(tx -> {
            ClusterJobGuard guard = ClusterJobGuard.acquire(tx, pl, "stock:tick");
            if (guard == null) return null;
            try (guard) {
            long cutoff = Sql.now(tx) - windowMinutes * 60_000L;

            for (Company c : Sql.list(tx, "SELECT * FROM companies WHERE listed=1 AND active=1", CompanyModels::company)) {
                if (c.price().signum() <= 0 || c.ipoPrice().signum() <= 0 || c.totalShares() <= 0) continue;
                List<String[]> trades = Sql.list(tx,
                        "SELECT price,qty FROM stock_trades WHERE company=? AND seller<>'IPO' AND ts>? ORDER BY id DESC LIMIT ?",
                        rs -> new String[]{rs.getString(1), rs.getString(2)}, c.id(), cutoff, maxTrades);
                if (trades.isEmpty()) continue;

                BigDecimal tradedValue = BigDecimal.ZERO;
                long tradedVolume = 0L;
                for (String[] trade : trades) {
                    BigDecimal tradePrice = new BigDecimal(trade[0]);
                    long qty = Long.parseLong(trade[1]);
                    if (tradePrice.signum() <= 0 || qty <= 0) continue;
                    tradedValue = tradedValue.add(tradePrice.multiply(BigDecimal.valueOf(qty)));
                    tradedVolume += qty;
                }
                if (tradedVolume <= 0) continue;

                int scale = Math.max(2, pl.currencies().getOrDefault(c.currency()).decimals() + 4);
                BigDecimal vwap = tradedValue.divide(BigDecimal.valueOf(tradedVolume), scale, RoundingMode.HALF_UP);
                BigDecimal targetDelta = vwap.subtract(c.price()).multiply(smoothing);
                BigDecimal maxDelta = c.price().multiply(maxStep);
                BigDecimal boundedDelta = targetDelta.max(maxDelta.negate()).min(maxDelta);
                BigDecimal unit = BigDecimal.ONE.movePointLeft(pl.currencies().getOrDefault(c.currency()).decimals());
                BigDecimal next = Money.scale(c.currency(), c.price().add(boundedDelta));
                if (next.compareTo(unit) < 0) next = unit;
                BigDecimal ceiling = c.ipoPrice().multiply(maxMult);
                if (next.compareTo(ceiling) > 0) next = ceiling;

                if (next.compareTo(c.price()) != 0) {
                    Sql.exec(tx, "UPDATE companies SET prev_price=price, price=? WHERE id=?", next, c.id());
                }
            }
            return null;
            }
        });
    }


    private static String meta(Tx tx, String k) throws SQLException {
        return Sql.one(tx, "SELECT value FROM meta WHERE " + tx.dialect().quoteIdentifier("key") + "=?", rs -> rs.getString(1), k);
    }

    private static void setMeta(Tx tx, String k, String v) throws SQLException {
        Sql.execUpsert(tx, "INSERT INTO meta(" + tx.dialect().quoteIdentifier("key") + ",value) VALUES(?,?)", "key", new String[]{"value"}, k, v);
    }

    /** Stores a history point per company and recomputes the market index (cap-weighted, continuous when the listing set changes). */
    public void snapshot() {
        long snapshotMinutes = Math.max(1L, Math.min(1_440L,
                pl.getConfig().getLong("stocks.snapshot-minutes", 10L)));
        pl.db().tx(tx -> {
            ClusterJobGuard guard = ClusterJobGuard.acquire(tx, pl, "stock:snapshot");
            if (guard == null) return null;
            try (guard) {
            long now = Sql.now(tx);
            long window = snapshotMinutes * 60_000L;
            BigDecimal cap = BigDecimal.ZERO;
            long vol = 0;
            List<String> ids = new ArrayList<>();
            for (Company c : Sql.list(tx, "SELECT * FROM companies WHERE listed=1 AND active=1 ORDER BY id", CompanyModels::company)) {
                if (c.price().signum() <= 0 || c.totalShares() <= 0) continue;
                Long v = Sql.one(tx, "SELECT SUM(qty) FROM stock_trades WHERE company=? AND seller<>'IPO' AND ts>?", rs -> rs.getLong(1), c.id(), now - window);
                long cv = v == null ? 0 : v;
                Sql.execUpsert(tx, "INSERT INTO stock_history(company,ts,price,volume) VALUES(?,?,?,?)", "company,ts", new String[]{"price","volume"}, c.id(), now, c.price(), cv);
                cap = cap.add(c.price().multiply(BigDecimal.valueOf(c.totalShares())));
                vol += cv;
                ids.add(c.id());
            }
            Sql.exec(tx, "DELETE FROM stock_history WHERE ts<?", now - 30L * 86_400_000L);
            if (ids.isEmpty() || cap.signum() <= 0) return null;
            String sig = String.join(",", ids);
            String divS = meta(tx, "stock_index_div"), lastS = meta(tx, "stock_index_last"), sigS = meta(tx, "stock_index_sig");
            BigDecimal last = Money.dec(lastS, BigDecimal.valueOf(1000));
            BigDecimal div = divS == null ? cap.divide(BigDecimal.valueOf(1000), 12, RoundingMode.HALF_UP) : Money.dec(divS, BigDecimal.ONE);
            if (divS != null && !sig.equals(sigS)) div = cap.divide(last, 12, RoundingMode.HALF_UP);
            BigDecimal idx = cap.divide(div, 4, RoundingMode.HALF_UP);
            setMeta(tx, "stock_index_div", div.toPlainString());
            setMeta(tx, "stock_index_sig", sig);
            setMeta(tx, "stock_index_last", idx.toPlainString());
            Sql.execUpsert(tx, "INSERT INTO stock_index(ts,value,volume) VALUES(?,?,?)", "ts", new String[]{"value","volume"}, now, idx, vol);
            Sql.exec(tx, "DELETE FROM stock_index WHERE ts<?", now - 30L * 86_400_000L);
            return null;
            }
        });
    }

    public CompletableFuture<IndexInfo> index() {
        return pl.db().tx(tx -> {
            long now = Sql.now(tx);
            List<BigDecimal> h = Sql.list(tx, "SELECT value FROM stock_index ORDER BY ts DESC LIMIT 24", rs -> new BigDecimal(rs.getString(1)));
            Collections.reverse(h);
            BigDecimal cur = Money.dec(meta(tx, "stock_index_last"), BigDecimal.valueOf(1000));
            BigDecimal old = Sql.one(tx, "SELECT value FROM stock_index WHERE ts<=? ORDER BY ts DESC LIMIT 1", rs -> new BigDecimal(rs.getString(1)), now - 86_400_000L);
            if (old == null && !h.isEmpty()) old = h.get(0);
            BigDecimal ch = old == null || old.signum() == 0 ? BigDecimal.ZERO : cur.subtract(old).multiply(BigDecimal.valueOf(100)).divide(old, 2, RoundingMode.HALF_UP);
            Long v = Sql.one(tx, "SELECT SUM(qty) FROM stock_trades WHERE seller<>'IPO' AND ts>?", rs -> rs.getLong(1), now - 86_400_000L);
            return new IndexInfo(cur, ch, v == null ? 0 : v, h);
        });
    }
}
