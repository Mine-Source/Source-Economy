package com.minesource.economy.market;

import com.minesource.economy.core.Acct;
import com.minesource.economy.core.Audit;
import com.minesource.economy.core.EcoException;
import com.minesource.economy.core.SourceEconomyPlugin;
import com.minesource.economy.core.ClusterJobGuard;
import com.minesource.economy.core.Inv;
import com.minesource.economy.core.ItemOperation;
import com.minesource.economy.core.Ledger;
import com.minesource.economy.core.Mailbox;
import com.minesource.economy.core.Money;
import com.minesource.economy.core.OperationStore;
import com.minesource.economy.core.Sql;
import com.minesource.economy.core.Taxes;
import com.minesource.economy.core.Tx;
import com.minesource.economy.market.MarketModels.Category;
import com.minesource.economy.market.MarketModels.Market;
import com.minesource.economy.market.MarketModels.Product;
import java.math.BigDecimal;
import java.sql.SQLException;
import java.time.DayOfWeek;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

public final class MarketService {
    private final SourceEconomyPlugin pl;
    private final ZoneId marketZone;

    public MarketService(SourceEconomyPlugin pl) {
        this.pl = pl;
        ZoneId configured;
        try { configured = ZoneId.of(pl.getConfig().getString("markets.timezone", "UTC")); }
        catch (Exception invalidZone) { configured = java.time.ZoneOffset.UTC; }
        this.marketZone = configured;
    }

    public record BuyResult(BigDecimal unit, BigDecimal total, BigDecimal tax, int qty, String currency) {}
    public record SellResult(BigDecimal gross, BigDecimal net, BigDecimal fee, int qty, String currency) {}
    public record SellLine(long productId, int qty) {}
    public record SellAllResult(BigDecimal net, int sold, int returned, String currency) {}

    // ---------- schedule ----------
    public ZoneId zone() { return marketZone; }

    public boolean isOpen(Market m) {
        return isOpenAt(m, System.currentTimeMillis());
    }

    /** Transactional checks use the shared SQL clock so nodes cannot disagree on market hours. */
    private boolean isOpenAt(Market m, long epochMillis) {
        LocalDateTime now = java.time.Instant.ofEpochMilli(epochMillis).atZone(zone()).toLocalDateTime();
        if (!m.days().isEmpty()) {
            String d = now.getDayOfWeek().name().substring(0, 3);
            boolean ok = false;
            for (String t : m.days().toUpperCase().split("[, ]+")) if (t.startsWith(d)) ok = true;
            if (!ok) return false;
        }
        if (m.openMin() >= 0 && m.closeMin() >= 0) {
            int cur = now.getHour() * 60 + now.getMinute();
            if (m.openMin() <= m.closeMin()) return cur >= m.openMin() && cur < m.closeMin();
            return cur >= m.openMin() || cur < m.closeMin();
        }
        return true;
    }

    public static String minToStr(int m) { return m < 0 ? "-" : String.format("%02d:%02d", m / 60, m % 60); }

    public static int strToMin(String s) {
        s = s.trim();
        if (s.equals("-") || s.isEmpty() || s.equalsIgnoreCase("none")) return -1;
        String[] p = s.split(":");
        int h = Integer.parseInt(p[0]);
        int m = p.length > 1 ? Integer.parseInt(p[1]) : 0;
        if (h < 0 || h > 23 || m < 0 || m > 59) throw new NumberFormatException();
        return h * 60 + m;
    }

    // ---------- queries ----------
    public CompletableFuture<List<Market>> markets() {
        return pl.db().read(tx -> Sql.list(tx, "SELECT * FROM markets ORDER BY is_shop DESC, name", MarketModels::market));
    }

    public CompletableFuture<Market> market(String id) {
        return pl.db().read(tx -> Sql.one(tx, "SELECT * FROM markets WHERE id=?", MarketModels::market, id));
    }

    public CompletableFuture<Market> shop() {
        return pl.db().read(tx -> Sql.one(tx, "SELECT * FROM markets WHERE is_shop=1 LIMIT 1", MarketModels::market));
    }

    public CompletableFuture<List<Category>> categories(String market) {
        return pl.db().read(tx -> Sql.list(tx, "SELECT * FROM market_categories WHERE market=? ORDER BY sort, name", MarketModels::category, market));
    }

    public CompletableFuture<Product> product(long id) {
        return pl.db().tx(tx -> {
            Product p = Sql.one(tx, "SELECT * FROM market_products WHERE id=?", MarketModels::product, id);
            return p == null ? null : applyRestock(tx, p);
        });
    }

    /** category null = every category. hidden = include inactive / out of rotation (admin). */
    public CompletableFuture<List<Product>> products(String market, String category, boolean hidden) {
        return pl.db().tx(tx -> {
            String sql = "SELECT * FROM market_products WHERE market=?" + (category != null ? " AND category=?" : "") + (hidden ? "" : " AND active=1 AND in_rotation=1") + " ORDER BY material";
            List<Product> raw = category != null ? Sql.list(tx, sql, MarketModels::product, market, category) : Sql.list(tx, sql, MarketModels::product, market);
            List<Product> out = new ArrayList<>();
            for (Product p : raw) out.add(applyRestock(tx, p));
            return out;
        });
    }

    private Product applyRestock(Tx tx, Product p) throws SQLException {
        if (p.restock() > 0 && p.maxStock() > 0 && p.stock() >= 0) {
            long now = Sql.now(tx);
            long hours = (now - p.lastRestock()) / 3_600_000L;
            if (hours > 0) {
                int ns = (int) Math.min(p.maxStock(), p.stock() + hours * p.restock());
                Sql.exec(tx, "UPDATE market_products SET stock=?, last_restock=last_restock+? "
                                + "WHERE id=? AND stock=? AND last_restock=?",
                        ns, hours * 3_600_000L, p.id(), p.stock(), p.lastRestock());
                return Sql.one(tx, "SELECT * FROM market_products WHERE id=?", MarketModels::product, p.id());
            }
        }
        return p;
    }

    private Market loadMarket(Tx tx, String id, boolean bypass) throws SQLException {
        Market m = Sql.one(tx, tx.dialect().selectForUpdate("SELECT * FROM markets WHERE id=?"), MarketModels::market, id);
        if (m == null || !m.enabled()) throw new EcoException("market-closed");
        if (!bypass && !isOpenAt(m, Sql.now(tx))) {
            throw new EcoException("market-closed-hours", minToStr(m.openMin()), minToStr(m.closeMin()));
        }
        return m;
    }

    // ---------- trading ----------
    public CompletableFuture<BuyResult> buy(Player p, long productId, int qty) {
        return buy(p, productId, qty, UUID.randomUUID().toString());
    }

    /** Stable operation key overload for callers that retry a purchase after a lost response. */
    public CompletableFuture<BuyResult> buy(Player p, long productId, int qty, String operationId) {
        UUID id = p.getUniqueId();
        boolean bypass = p.hasPermission("sourceeconomy.market.admin");
        UUID taxSub = Taxes.subject(p);
        if (operationId == null || operationId.isBlank() || operationId.length() > 96) {
            return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        }
        return pl.db().tx(tx -> {
            String fingerprint = OperationStore.fingerprint("MARKET_BUY", id.toString(), Long.toString(productId),
                    Integer.toString(qty), taxSub == null ? null : taxSub.toString(), Boolean.toString(bypass));
            if (!OperationStore.begin(tx, operationId, "MARKET_BUY", fingerprint)) {
                String stored = OperationStore.result(tx, operationId);
                if (stored == null) throw new EcoException("operation-incomplete");
                String[] fields = stored.split("\\|", 5);
                if (fields.length != 5) throw new EcoException("operation-incomplete");
                try {
                    return new BuyResult(new BigDecimal(fields[0]), new BigDecimal(fields[1]),
                            new BigDecimal(fields[2]), Integer.parseInt(fields[3]), fields[4]);
                } catch (RuntimeException invalid) {
                    throw new EcoException("operation-incomplete");
                }
            }
            if (qty <= 0 || qty > 100_000) throw new EcoException("invalid-amount");
            Product pr = Sql.one(tx, tx.dialect().selectForUpdate("SELECT * FROM market_products WHERE id=?"), MarketModels::product, productId);
            if (pr == null) throw new EcoException("product-gone");
            Market m = loadMarket(tx, pr.market(), bypass);
            if (!pr.active() || (!pr.inRotation() && !bypass)) throw new EcoException("product-unavailable");
            if (pr.buy() == null) throw new EcoException("not-for-sale");
            pr = applyRestock(tx, pr);
            if (pr.stock() >= 0 && pr.stock() < qty) throw new EcoException("out-of-stock");
            if (pr.limit() > 0) {
                long now = Sql.now(tx);
                long win = Math.max(1, pr.limitHours()) * 3_600_000L;
                long[] row = Sql.one(tx, "SELECT window_start,count FROM market_limits WHERE product_id=? AND player=?", rs -> new long[]{rs.getLong(1), rs.getLong(2)}, pr.id(), id);
                long ws = now, cnt = 0;
                if (row != null && now - row[0] < win) { ws = row[0]; cnt = row[1]; }
                if (cnt + qty > pr.limit()) throw new EcoException("limit-reached", pr.limit(), pr.limitHours());
                Sql.execUpsert(tx, "INSERT INTO market_limits(product_id,player,window_start,count) VALUES(?,?,?,?)", "product_id,player", new String[]{"window_start","count"}, pr.id(), id, ws, cnt + qty);
            }
            String cur = m.currency();
            if (m.discountPct().signum() < 0 || m.discountPct().compareTo(BigDecimal.valueOf(100)) > 0
                    || m.taxPct().signum() < 0 || m.taxPct().compareTo(BigDecimal.valueOf(100)) > 0) {
                throw new EcoException("invalid-number");
            }
            BigDecimal unit = pr.effectiveBuy(m.discountPct());
            if (unit == null || unit.signum() <= 0) throw new EcoException("invalid-amount");
            BigDecimal total = Money.scale(cur, unit.multiply(BigDecimal.valueOf(qty)));
            BigDecimal tax = Money.scale(cur, Money.pct(total, m.taxPct()).add(Taxes.compute(tx, "SALES", cur, total, taxSub)));
            Ledger.add(tx, Acct.player(id), cur, total.add(tax).negate());
            if (total.signum() > 0) Ledger.add(tx, Acct.SYSTEM, cur, total);
            if (tax.signum() > 0) Ledger.add(tx, Acct.TREASURY, cur, tax);
            Ledger.recordLinked(tx, "MARKET_BUY", Acct.player(id), Acct.SYSTEM, cur, total, BigDecimal.ZERO, tax,
                    m.id() + ":" + pr.material() + "x" + qty, operationId);
            if (pr.stock() >= 0) Sql.exec(tx, "UPDATE market_products SET stock=stock-? WHERE id=?", qty, pr.id());
            Mailbox.add(tx, id, Inv.decodeOr(pr.itemData(), pr.material()), qty, "market:" + m.name(), operationId + ":item");
            BuyResult result = new BuyResult(unit, total, tax, qty, cur);
            OperationStore.complete(tx, operationId, unit.toPlainString() + "|" + total.toPlainString() + "|"
                    + tax.toPlainString() + "|" + qty + "|" + cur);
            return result;
        });
    }

    private SellResult sellTx(Tx tx, UUID id, UUID taxSub, boolean bypass, Product given, int qty,
                              String operationId) throws SQLException {
        Product pr = Sql.one(tx, tx.dialect().selectForUpdate("SELECT * FROM market_products WHERE id=?"), MarketModels::product, given.id());
        if (pr == null) throw new EcoException("product-gone");
        Market m = loadMarket(tx, pr.market(), bypass);
        if (!pr.active()) throw new EcoException("product-unavailable");
        if (pr.sell() == null) throw new EcoException("not-buyable");
        pr = applyRestock(tx, pr);
        if (pr.maxStock() > 0 && pr.stock() >= 0 && (long) pr.stock() + qty > pr.maxStock()) throw new EcoException("market-full");
        BigDecimal gross = Money.scale(m.currency(), pr.sell().multiply(BigDecimal.valueOf(qty)));
        Ledger.Settlement st = Ledger.settleLinked(tx, Acct.SYSTEM, Acct.player(id), m.currency(), gross,
                m.commissionPct(), "INCOME", taxSub, "MARKET_SELL",
                m.id() + ":" + pr.material() + "x" + qty, operationId);
        if (pr.stock() >= 0) Sql.exec(tx, "UPDATE market_products SET stock=stock+? WHERE id=?", qty, pr.id());
        return new SellResult(gross, st.net(), st.commission().add(st.tax()), qty, m.currency());
    }

    public CompletableFuture<SellResult> sell(Player p, Product prod, int qty) {
        UUID id = p.getUniqueId();
        ItemStack tmpl = Inv.decodeOr(prod.itemData(), prod.material());
        if (qty <= 0) return CompletableFuture.failedFuture(new EcoException("not-enough-items"));
        final ItemOperation operation;
        try {
            operation = Mailbox.prepareRemoval(p, tmpl, qty, "market-sell");
        } catch (RuntimeException | LinkageError error) {
            return CompletableFuture.failedFuture(error);
        }
        boolean bypass = p.hasPermission("sourceeconomy.market.admin");
        UUID taxSub = Taxes.subject(p);
        CompletableFuture<SellResult> f = pl.db().tx(tx -> {
            String operationId = operation.operationId();
            String fingerprint = OperationStore.fingerprint("MARKET_SELL", id.toString(), Long.toString(prod.id()),
                    Integer.toString(qty), operation.itemData(), operation.source());
            if (!OperationStore.begin(tx, operationId, "MARKET_SELL", fingerprint)) {
                String stored = OperationStore.result(tx, operationId);
                if (stored == null) throw new EcoException("operation-incomplete");
                String[] fields = stored.split("\\|", 5);
                if (fields.length != 5) throw new EcoException("operation-incomplete");
                try {
                    return new SellResult(new BigDecimal(fields[0]), new BigDecimal(fields[1]),
                            new BigDecimal(fields[2]), Integer.parseInt(fields[3]), fields[4]);
                } catch (RuntimeException invalid) {
                    throw new EcoException("operation-incomplete");
                }
            }
            SellResult result = sellTx(tx, id, taxSub, bypass, prod, qty, operationId);
            Mailbox.commitItemOperation(tx, operation);
            OperationStore.complete(tx, operationId, result.gross().toPlainString() + "|"
                    + result.net().toPlainString() + "|" + result.fee().toPlainString() + "|"
                    + result.qty() + "|" + result.currency());
            return result;
        });
        f.whenComplete((r, t) -> { if (t != null) Mailbox.refundItemOperation(operation); });
        return f;
    }

    public void refund(UUID id, ItemStack tmpl, int qty) {
        Mailbox.refund(id, tmpl, qty, "refund");
    }

    private record SellOperationLine(Product product, ItemOperation operation) {}

    /** Sells plain items in bulk; each inventory debit has a durable operation receipt. */
    public CompletableFuture<SellAllResult> sellAll(Player p, List<Product> prods) {
        UUID id = p.getUniqueId();
        boolean bypass = p.hasPermission("sourceeconomy.market.admin");
        UUID taxSub = Taxes.subject(p);
        List<SellOperationLine> lines = new ArrayList<>();
        java.util.Set<String> seenMaterials = new java.util.HashSet<>();
        try {
            for (Product product : prods) {
                if (product.sell() == null || product.itemData() != null || !seenMaterials.add(product.material())) continue;
                Material material = Material.matchMaterial(product.material());
                if (material == null || material.isAir()) continue;
                ItemStack template = new ItemStack(material);
                int count = Inv.count(p, template);
                if (count <= 0) continue;
                ItemOperation operation = Mailbox.prepareRemoval(p, template, count, "market-sellall");
                lines.add(new SellOperationLine(product, operation));
            }
        } catch (RuntimeException | LinkageError error) {
            for (SellOperationLine line : lines) Mailbox.refundItemOperation(line.operation());
            return CompletableFuture.failedFuture(error);
        }
        if (lines.isEmpty()) return CompletableFuture.failedFuture(new EcoException("nothing-to-sell"));
        return pl.db().tx(tx -> {
            BigDecimal net = BigDecimal.ZERO;
            int sold = 0, returned = 0;
            String cur = pl.currencies().defId();
            for (SellOperationLine line : lines) {
                Product product = line.product();
                ItemOperation operation = line.operation();
                String operationId = operation.operationId();
                String fingerprint = OperationStore.fingerprint("MARKET_SELL_ALL_LINE", id.toString(),
                        Long.toString(product.id()), Integer.toString(operation.amount()),
                        operation.itemData(), operation.source());
                Tx.Mark mark = tx.savepoint("sell_line");
                if (!OperationStore.begin(tx, operationId, "MARKET_SELL_ALL_LINE", fingerprint)) {
                    String stored = OperationStore.result(tx, operationId);
                    if (stored == null) throw new EcoException("operation-incomplete");
                    String[] fields = stored.split("\\|", 3);
                    if (fields.length < 2) throw new EcoException("operation-incomplete");
                    try {
                        if ("SOLD".equals(fields[0]) && fields.length == 3) {
                            net = net.add(new BigDecimal(fields[1]));
                            cur = fields[2];
                            sold += operation.amount();
                        } else if ("RETURNED".equals(fields[0])) {
                            returned += operation.amount();
                        } else {
                            throw new EcoException("operation-incomplete");
                        }
                    } catch (NumberFormatException invalid) {
                        throw new EcoException("operation-incomplete");
                    }
                    tx.release(mark);
                    continue;
                }

                SellResult result = null;
                try {
                    result = sellTx(tx, id, taxSub, bypass, product, operation.amount(), operationId);
                    tx.release(mark);
                } catch (EcoException rejected) {
                    tx.rollbackTo(mark);
                    Mailbox.add(tx, id, operation.itemData(), operation.amount(), "sellall-return", operationId + ":return");
                    Mailbox.commitItemOperation(tx, operation);
                    OperationStore.begin(tx, operationId, "MARKET_SELL_ALL_LINE", fingerprint);
                    OperationStore.complete(tx, operationId, "RETURNED|" + operation.amount());
                    returned += operation.amount();
                    continue;
                }
                Mailbox.commitItemOperation(tx, operation);
                OperationStore.complete(tx, operationId, "SOLD|" + result.net().toPlainString() + "|" + result.currency());
                net = net.add(result.net());
                cur = result.currency();
                sold += operation.amount();
            }
            return new SellAllResult(net, sold, returned, cur);
        }).whenComplete((r, t) -> {
            if (t != null) for (SellOperationLine line : lines) Mailbox.refundItemOperation(line.operation());
        });
    }

    // ---------- admin ----------
    public CompletableFuture<Void> createMarket(String actor, String id, String name, String currency) {
        return pl.db().tx(tx -> {
            if (id == null || !id.matches("[a-z0-9_-]{1,32}") || name == null || name.isBlank() || name.length() > 64) throw new EcoException("invalid-number");
            if (!pl.currencies().exists(currency)) throw new EcoException("unknown-currency", currency);
            if (Sql.count(tx, "SELECT COUNT(*) FROM markets WHERE id=?", id) > 0) throw new EcoException("market-exists");
            Sql.exec(tx, "INSERT INTO markets(id,name,icon,currency) VALUES(?,?,?,?)", id, name, "CHEST", currency);
            Audit.log(tx, actor, "market.create", id, name);
            return null;
        });
    }

    public CompletableFuture<Void> deleteMarket(String actor, String id) {
        return pl.db().tx(tx -> {
            Sql.list(tx, tx.dialect().selectForUpdate(
                            "SELECT id FROM market_products WHERE market=? ORDER BY id"),
                    rs -> rs.getLong(1), id);
            Market m = Sql.one(tx, tx.dialect().selectForUpdate(
                    "SELECT * FROM markets WHERE id=?"), MarketModels::market, id);
            if (m == null) return null;
            if (m.isShop()) throw new EcoException("shop-undeletable");
            Sql.exec(tx, "DELETE FROM market_limits WHERE product_id IN (SELECT id FROM market_products WHERE market=?)", id);
            Sql.exec(tx, "DELETE FROM market_products WHERE market=?", id);
            Sql.exec(tx, "DELETE FROM market_categories WHERE market=?", id);
            Sql.exec(tx, "DELETE FROM markets WHERE id=?", id);
            Audit.log(tx, actor, "market.delete", id, "");
            return null;
        });
    }

    public CompletableFuture<Void> createCategory(String market, String id, String name, String icon) {
        return pl.db().tx(tx -> {
            if (Sql.count(tx, "SELECT COUNT(*) FROM market_categories WHERE market=? AND id=?", market, id) > 0) throw new EcoException("category-exists");
            Sql.exec(tx, "INSERT INTO market_categories(market,id,name,icon,sort) VALUES(?,?,?,?,?)", market, id, name, icon, (int) Sql.count(tx, "SELECT COUNT(*) FROM market_categories WHERE market=?", market));
            return null;
        });
    }

    public CompletableFuture<Void> deleteCategory(String market, String id) {
        return pl.db().tx(tx -> {
            Sql.exec(tx, "UPDATE market_products SET category='' WHERE market=? AND category=?", market, id);
            Sql.exec(tx, "DELETE FROM market_categories WHERE market=? AND id=?", market, id);
            return null;
        });
    }

    public CompletableFuture<Long> addProduct(String actor, String market, String category, ItemStack item, BigDecimal buy, BigDecimal sell) {
        if (item == null || item.getType().isAir() || (buy == null && sell == null)
                || (buy != null && buy.signum() <= 0) || (sell != null && sell.signum() <= 0)) {
            return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        }
        boolean plain = !item.hasItemMeta();
        String data = plain ? null : Inv.encode(item);
        String material = item.getType().name();
        return pl.db().tx(tx -> {
            if (Sql.count(tx, "SELECT COUNT(*) FROM markets WHERE id=?", market) == 0) throw new EcoException("market-closed");
            if (category != null && !category.isBlank()
                    && Sql.count(tx, "SELECT COUNT(*) FROM market_categories WHERE market=? AND id=?", market, category) == 0) throw new EcoException("invalid-number");
            long id = Sql.insert(tx, "INSERT INTO market_products(market,category,material,item_data,buy_price,sell_price,last_restock) VALUES(?,?,?,?,?,?,?)",
                    market, category == null ? "" : category, material, data, buy, sell, Sql.now(tx));
            Audit.log(tx, actor, "market.product.add", market, material);
            return id;
        });
    }

    public CompletableFuture<Void> deleteProduct(String actor, long id) {
        return pl.db().tx(tx -> {
            Sql.list(tx, tx.dialect().selectForUpdate("SELECT id FROM market_products WHERE id=?"),
                    rs -> rs.getLong(1), id);
            Sql.exec(tx, "DELETE FROM market_limits WHERE product_id=?", id);
            Sql.exec(tx, "DELETE FROM market_products WHERE id=?", id);
            Audit.log(tx, actor, "market.product.delete", String.valueOf(id), "");
            return null;
        });
    }

    /** Applies rotations whose interval elapsed. Runs periodically. */
    public void rotate() {
        pl.db().tx(tx -> {
            ClusterJobGuard guard = ClusterJobGuard.acquire(tx, pl, "market:rotation");
            if (guard == null) return null;
            try (guard) {
            List<Market> ms = Sql.list(tx, "SELECT * FROM markets WHERE rot_enabled=1", MarketModels::market);
            long now = Sql.now(tx);
            for (Market m : ms) {
                if (now - m.lastRot() < m.rotIntervalMin() * 60_000L) continue;
                List<Long> ids = Sql.list(tx, "SELECT id FROM market_products WHERE market=? AND active=1", rs -> rs.getLong(1), m.id());
                Collections.shuffle(ids);
                Sql.exec(tx, "UPDATE market_products SET in_rotation=0 WHERE market=?", m.id());
                for (int i = 0; i < Math.min(m.rotSize(), ids.size()); i++) Sql.exec(tx, "UPDATE market_products SET in_rotation=1 WHERE id=?", ids.get(i));
                Sql.exec(tx, "UPDATE markets SET last_rot=? WHERE id=?", now, m.id());
            }
            return null;
            }
        });
    }

    /** Seeds the default shop on first run. */
    public void seedShop() throws Exception {
        pl.db().tx(tx -> {
            ClusterJobGuard guard = ClusterJobGuard.acquire(tx, pl, "market:seed");
            if (guard == null) return null;
            try (guard) {
            if (Sql.count(tx, "SELECT COUNT(*) FROM markets WHERE is_shop=1") > 0) return null;
            String cur = pl.currencies().defId();
            Sql.exec(tx, "INSERT INTO markets(id,name,icon,currency,is_shop) VALUES('shop','Tienda','EMERALD',?,1)", cur);
            String[][] cats = {{"blocks", "Bloques", "GRASS_BLOCK"}, {"ores", "Minerales", "DIAMOND"}, {"food", "Comida", "BREAD"}, {"tools", "Herramientas", "IRON_PICKAXE"}, {"redstone", "Redstone", "REDSTONE"}, {"misc", "Varios", "ENDER_PEARL"}};
            int s = 0;
            for (String[] c : cats) Sql.exec(tx, "INSERT INTO market_categories(market,id,name,icon,sort) VALUES('shop',?,?,?,?)", c[0], c[1], c[2], s++);
            Object[][] items = {
                {"blocks", "COBBLESTONE", 6, 1}, {"blocks", "STONE", 8, 2}, {"blocks", "OAK_LOG", 12, 3}, {"blocks", "SAND", 8, 2}, {"blocks", "GLASS", 10, 3}, {"blocks", "DIRT", 3, 0.5},
                {"blocks", "BRICKS", 40, 8}, {"blocks", "OBSIDIAN", 120, 25}, {"blocks", "NETHERRACK", 4, 0.5},
                {"ores", "COAL", 15, 5}, {"ores", "IRON_INGOT", 40, 15}, {"ores", "GOLD_INGOT", 80, 30}, {"ores", "DIAMOND", 400, 150}, {"ores", "EMERALD", 300, 100},
                {"ores", "LAPIS_LAZULI", 20, 6}, {"ores", "COPPER_INGOT", 12, 4}, {"ores", "NETHERITE_INGOT", 4000, 1500},
                {"food", "BREAD", 12, 3}, {"food", "COOKED_BEEF", 20, 6}, {"food", "APPLE", 8, 2}, {"food", "CARROT", 5, 1}, {"food", "WHEAT", 4, 1}, {"food", "GOLDEN_CARROT", 40, 10},
                {"tools", "IRON_PICKAXE", 200, 50}, {"tools", "IRON_SWORD", 160, 40}, {"tools", "DIAMOND_PICKAXE", 900, 200}, {"tools", "BOW", 90, 20}, {"tools", "ARROW", 4, 1}, {"tools", "SHIELD", 110, 25},
                {"redstone", "REDSTONE", 10, 3}, {"redstone", "PISTON", 60, 15}, {"redstone", "HOPPER", 100, 25}, {"redstone", "REPEATER", 25, 6}, {"redstone", "OBSERVER", 45, 10},
                {"misc", "ENDER_PEARL", 60, 15}, {"misc", "BLAZE_ROD", 50, 12}, {"misc", "SLIME_BALL", 25, 6}, {"misc", "BONE", 8, 2}, {"misc", "STRING", 6, 1.5}, {"misc", "GUNPOWDER", 20, 5}
            };
            long now = Sql.now(tx);
            for (Object[] it : items) {
                if (Material.matchMaterial((String) it[1]) == null) continue;
                Sql.exec(tx, "INSERT INTO market_products(market,category,material,buy_price,sell_price,last_restock) VALUES('shop',?,?,?,?,?)",
                        it[0], it[1], new BigDecimal(String.valueOf(it[2])), new BigDecimal(String.valueOf(it[3])), now);
            }
            return null;
            }
        }).get();
    }
}
