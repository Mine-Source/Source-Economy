package com.minesource.economy.company;

import com.minesource.economy.company.CompanyModels.Company;
import com.minesource.economy.company.CompanyModels.Member;
import com.minesource.economy.company.CompanyModels.Product;
import com.minesource.economy.core.Acct;
import com.minesource.economy.core.ClusterEvents;
import com.minesource.economy.core.ClusterNodeStore;
import com.minesource.economy.core.ClusterJobGuard;
import com.minesource.economy.core.Audit;
import com.minesource.economy.core.EcoException;
import com.minesource.economy.core.Db;
import com.minesource.economy.core.SourceEconomyPlugin;
import com.minesource.economy.core.Inv;
import com.minesource.economy.core.ItemOperation;
import com.minesource.economy.core.Ledger;
import com.minesource.economy.core.Mailbox;
import com.minesource.economy.core.Money;
import com.minesource.economy.core.OperationStore;
import com.minesource.economy.core.Notify;
import com.minesource.economy.core.Msg;
import com.minesource.economy.core.Players;
import com.minesource.economy.core.Sql;
import com.minesource.economy.core.Tx;
import com.minesource.economy.core.Tasks;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

public final class CompanyService {
    private final SourceEconomyPlugin pl;
    private final Set<Long> serviceDispatching = ConcurrentHashMap.newKeySet();
    private final String serviceWorkerId = UUID.randomUUID().toString();
    public final Map<String, String> currencyOf = new ConcurrentHashMap<>();

    private record ServiceDelivery(long id, String player, String command, int attempts) {}

    public CompanyService(SourceEconomyPlugin pl) { this.pl = pl; }

    public String cur(String companyId) {
        synchronized (currencyOf) {
            String c = currencyOf.get(companyId);
            return c == null ? pl.currencies().defId() : c;
        }
    }

    private void cacheCurrency(String companyId, String currency) {
        synchronized (currencyOf) { currencyOf.put(companyId, currency); }
    }

    public CompletableFuture<Void> reloadCurrencyCache() {
        return list().thenAccept(companies -> {
            Map<String, String> refreshed = new java.util.HashMap<>();
            for (Company company : companies) refreshed.put(company.id(), company.currency());
            synchronized (currencyOf) {
                currencyOf.clear();
                currencyOf.putAll(refreshed);
            }
        });
    }

    // ---------- queries ----------
    public CompletableFuture<List<Company>> list() {
        return pl.db().read(tx -> Sql.list(tx, "SELECT * FROM companies WHERE active=1 ORDER BY name", CompanyModels::company));
    }

    public CompletableFuture<List<Company>> mine(UUID u) {
        return pl.db().read(tx -> Sql.list(tx, "SELECT c.* FROM companies c JOIN company_members m ON m.company=c.id WHERE m.uuid=? AND c.active=1 ORDER BY c.name", CompanyModels::company, u.toString()));
    }

    public CompletableFuture<Company> get(String id) {
        return pl.db().read(tx -> Sql.one(tx, "SELECT * FROM companies WHERE id=?", CompanyModels::company, id));
    }

    public CompletableFuture<List<Member>> members(String id) {
        return pl.db().read(tx -> Sql.list(tx, "SELECT * FROM company_members WHERE company=? ORDER BY CASE role WHEN 'CEO' THEN 0 WHEN 'DIRECTOR' THEN 1 ELSE 2 END, name", CompanyModels::member, id));
    }

    public CompletableFuture<Member> member(String id, UUID u) {
        return pl.db().read(tx -> Sql.one(tx, "SELECT * FROM company_members WHERE company=? AND uuid=?", CompanyModels::member, id, u.toString()));
    }

    public CompletableFuture<List<Product>> products(String id, boolean all) {
        return pl.db().read(tx -> Sql.list(tx, "SELECT * FROM company_products WHERE company=?" + (all ? "" : " AND active=1") + " ORDER BY kind, name", CompanyModels::product, id));
    }

    public CompletableFuture<Product> product(long id) {
        return pl.db().read(tx -> Sql.one(tx, "SELECT * FROM company_products WHERE id=?", CompanyModels::product, id));
    }

    public CompletableFuture<BigDecimal> balance(String id) {
        return pl.db().read(tx -> Ledger.bal(tx, Acct.company(id), cur(id)));
    }

    public CompletableFuture<Map<String, BigDecimal>> report(String id, long since) {
        return pl.db().read(tx -> {
            Map<String, BigDecimal> m = new LinkedHashMap<>();
            for (String[] r : Sql.list(tx, "SELECT kind, amount FROM company_ledger WHERE company=? AND ts>=? ORDER BY id",
                    rs -> new String[]{rs.getString(1), rs.getString(2)}, id, since)) {
                m.merge(r[0], new BigDecimal(r[1]), BigDecimal::add);
            }
            BigDecimal inventoryCost = BigDecimal.ZERO;
            for (String amount : Sql.list(tx,
                    "SELECT total_cost FROM company_inventory_ledger WHERE company=? AND ts>=? "
                            + "AND kind IN ('COGS','TRANSFER_OUT') ORDER BY id",
                    rs -> rs.getString(1), id, since)) {
                inventoryCost = inventoryCost.add(new BigDecimal(amount));
            }
            if (inventoryCost.signum() != 0) m.put("INVENTORY_COST", inventoryCost);
            return m;
        });
    }

    public record LedgerRow(long ts, String kind, BigDecimal amount, String note) {}
    public record InventoryLedgerRow(long ts, String product, String kind, int quantity,
                                     BigDecimal totalCost, String operationId) {}

    public CompletableFuture<List<LedgerRow>> ledger(String id) {
        return pl.db().read(tx -> Sql.list(tx, "SELECT ts,kind,amount,note FROM company_ledger WHERE company=? ORDER BY id DESC LIMIT 300",
                rs -> new LedgerRow(rs.getLong(1), rs.getString(2), new BigDecimal(rs.getString(3)), rs.getString(4)), id));
    }

    public CompletableFuture<List<InventoryLedgerRow>> inventoryLedger(String id) {
        return pl.db().read(tx -> Sql.list(tx,
                "SELECT l.ts,p.name,l.kind,l.quantity,l.total_cost,COALESCE(l.operation_id,'') "
                        + "FROM company_inventory_ledger l JOIN company_products p ON p.id=l.product_id "
                        + "WHERE l.company=? ORDER BY l.id DESC LIMIT 300",
                rs -> new InventoryLedgerRow(rs.getLong(1), rs.getString(2), rs.getString(3),
                        rs.getInt(4), new BigDecimal(rs.getString(5)), rs.getString(6)), id));
    }

    public CompletableFuture<BigDecimal> distributableProfit(String id) {
        return pl.db().read(tx -> {
            String value = Sql.one(tx, "SELECT distributable_profit FROM companies WHERE id=?",
                    rs -> rs.getString(1), id);
            return value == null ? BigDecimal.ZERO : new BigDecimal(value);
        });
    }

    public CompletableFuture<BigDecimal> legacyDistributableProfit(String id) {
        return pl.db().read(tx -> {
            String value = Sql.one(tx, "SELECT legacy_distributable_profit FROM companies WHERE id=?",
                    rs -> rs.getString(1), id);
            return value == null ? BigDecimal.ZERO : new BigDecimal(value);
        });
    }

    /** Explicit administrator review is required before pre-cost-accounting profit can fund dividends. */
    public CompletableFuture<BigDecimal> approveLegacyProfit(Player p, String id, BigDecimal amount,
                                                              String operationId) {
        if (p == null || id == null || amount == null || operationId == null
                || operationId.isBlank() || operationId.length() > 64
                || !p.hasPermission("sourceeconomy.company.admin")) {
            return CompletableFuture.failedFuture(new EcoException("no-permission"));
        }
        UUID actor = p.getUniqueId();
        return pl.db().tx(tx -> {
            Company company = load(tx, id);
            BigDecimal scaled = Money.scale(company.currency(), amount);
            if (scaled.signum() <= 0) throw new EcoException("invalid-amount");
            String fingerprint = OperationStore.fingerprint("COMPANY_LEGACY_PROFIT_APPROVAL",
                    actor.toString(), id, scaled.stripTrailingZeros().toPlainString());
            if (!OperationStore.begin(tx, operationId, "COMPANY_LEGACY_PROFIT_APPROVAL", fingerprint)) {
                String previous = OperationStore.result(tx, operationId);
                if (previous == null) throw new EcoException("operation-incomplete");
                try { return new BigDecimal(previous); }
                catch (NumberFormatException invalid) { throw new EcoException("operation-incomplete"); }
            }
            String legacyRaw = Sql.one(tx, "SELECT legacy_distributable_profit FROM companies WHERE id=?",
                    rs -> rs.getString(1), id);
            String currentRaw = Sql.one(tx, "SELECT distributable_profit FROM companies WHERE id=?",
                    rs -> rs.getString(1), id);
            BigDecimal legacy = legacyRaw == null ? BigDecimal.ZERO : new BigDecimal(legacyRaw);
            BigDecimal current = currentRaw == null ? BigDecimal.ZERO : new BigDecimal(currentRaw);
            if (legacy.compareTo(scaled) < 0) throw new EcoException("company-insufficient");
            BigDecimal nextLegacy = Money.scale(company.currency(), legacy.subtract(scaled));
            BigDecimal nextCurrent = Money.scale(company.currency(), current.add(scaled));
            Sql.exec(tx, "UPDATE companies SET legacy_distributable_profit=?,distributable_profit=? WHERE id=?",
                    nextLegacy, nextCurrent, id);
            Audit.log(tx, actor.toString(), "company.legacy-profit-approve", id, scaled.toPlainString());
            OperationStore.complete(tx, operationId, nextCurrent.toPlainString());
            return nextCurrent;
        });
    }

    static void book(Tx tx, String company, String kind, BigDecimal amount, String note) throws SQLException {
        Sql.exec(tx, "INSERT INTO company_ledger(company,ts,kind,amount,note) VALUES(?,?,?,?,?)",
                company, Sql.now(tx), kind, amount, note);
    }

    private static void inventoryBook(Tx tx, String company, long productId, String kind,
                                      int quantity, BigDecimal totalCost, String operationId) throws SQLException {
        if (quantity <= 0 || totalCost == null) throw new EcoException("invalid-amount");
        Sql.exec(tx, "INSERT INTO company_inventory_ledger(company,product_id,ts,kind,quantity,total_cost,operation_id) "
                        + "VALUES(?,?,?,?,?,?,?)",
                company, productId, Sql.now(tx), kind, quantity, totalCost, operationId);
    }

    private static void adjustDistributableProfit(Tx tx, String company, BigDecimal delta) throws SQLException {
        if (delta == null || delta.signum() == 0) return;
        String current = Sql.one(tx, "SELECT distributable_profit FROM companies WHERE id=?",
                rs -> rs.getString(1), company);
        if (current == null) throw new SQLException("Company profit account is missing: " + company);
        BigDecimal next = new BigDecimal(current).add(delta);
        Sql.exec(tx, "UPDATE companies SET distributable_profit=? WHERE id=?", next.toPlainString(), company);
    }

    /** Owner withdrawals consume retained distributable profit before returning capital. */
    private static void consumeDistributableProfit(Tx tx, String company, BigDecimal amount) throws SQLException {
        if (amount == null || amount.signum() <= 0) return;
        String current = Sql.one(tx, "SELECT distributable_profit FROM companies WHERE id=?",
                rs -> rs.getString(1), company);
        if (current == null) throw new SQLException("Company profit account is missing: " + company);
        BigDecimal next = new BigDecimal(current).subtract(amount).max(BigDecimal.ZERO);
        Sql.exec(tx, "UPDATE companies SET distributable_profit=? WHERE id=?", next.toPlainString(), company);
    }

    /** Records a real cash operating expense, not a shareholder withdrawal or capital movement. */
    public static void recordOperatingExpense(Tx tx, String company, BigDecimal amount) throws SQLException {
        if (amount == null || amount.signum() <= 0) return;
        adjustDistributableProfit(tx, company, amount.negate());
        book(tx, company, "EXPENSE", amount.negate(), "mantenimiento empresarial");
    }

    private static boolean authorizedAdmin(Player p, boolean requested) {
        return requested && p != null && p.hasPermission("sourceeconomy.company.admin");
    }

    // ---------- permissions ----------
    private Member need(Tx tx, String company, UUID actor, String flag, boolean admin) throws SQLException {
        Member m = Sql.one(tx, "SELECT * FROM company_members WHERE company=? AND uuid=?", CompanyModels::member, company, actor.toString());
        if (m == null) {
            if (admin) return new Member(company, actor.toString(), "admin", "CEO", BigDecimal.ZERO, "", 0);
            throw new EcoException("no-permission");
        }
        if (flag != null && !m.has(flag) && !admin) throw new EcoException("no-permission");
        return m;
    }

    private Company load(Tx tx, String id) throws SQLException {
        Company c = Sql.one(tx, tx.dialect().selectForUpdate("SELECT * FROM companies WHERE id=?"), CompanyModels::company, id);
        if (c == null || !c.active()) throw new EcoException("company-gone");
        return c;
    }

    // ---------- lifecycle ----------
    public CompletableFuture<String> create(Player p, String name, String ticker) {
        if (p == null || ticker == null) return CompletableFuture.failedFuture(new EcoException("company-bad-ticker"));
        String canonicalTicker = ticker.trim().toUpperCase(java.util.Locale.ROOT);
        String operationId = "company-create:" + p.getUniqueId() + ":" + canonicalTicker.toLowerCase(java.util.Locale.ROOT);
        return create(p, name, canonicalTicker, operationId);
    }

    public CompletableFuture<String> create(Player p, String name, String ticker, String operationId) {
        if (p == null || name == null || ticker == null || operationId == null
                || operationId.isBlank() || operationId.length() > 120) {
            return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        }
        if (!p.hasPermission("sourceeconomy.company.create")) {
            return CompletableFuture.failedFuture(new EcoException("no-permission"));
        }
        UUID id = p.getUniqueId();
        String pname = p.getName();
        String t = ticker.trim().toUpperCase(java.util.Locale.ROOT);
        if (!t.matches("[A-Z]{2,5}")) return CompletableFuture.failedFuture(new EcoException("company-bad-ticker"));
        String cleanName = name.trim();
        if (cleanName.length() < 3 || cleanName.length() > 32) {
            return CompletableFuture.failedFuture(new EcoException("company-bad-name"));
        }
        String cur = pl.currencies().defId();
        BigDecimal rawCost = Money.dec(pl.getConfig().getString("companies.creation-cost", "5000"), BigDecimal.ZERO);
        BigDecimal rawPrice = Money.dec(pl.getConfig().getString("companies.initial-share-price", "10"), BigDecimal.TEN);
        BigDecimal cost = Money.scale(cur, rawCost);
        BigDecimal price = Money.scale(cur, rawPrice);
        int shares = pl.getConfig().getInt("companies.initial-shares", 1000);
        int max = Math.max(1, pl.getConfig().getInt("companies.max-per-player", 3));
        return pl.db().tx(tx -> {
            String fingerprint = OperationStore.fingerprint("COMPANY_CREATE", id.toString(), cleanName, t);
            if (!OperationStore.begin(tx, operationId, "COMPANY_CREATE", fingerprint)) {
                String previous = OperationStore.result(tx, operationId);
                if (previous == null || previous.isBlank()) throw new EcoException("operation-incomplete");
                return previous;
            }
            if (shares <= 0 || rawPrice.signum() <= 0 || price.signum() <= 0 || rawCost.signum() < 0
                    || rawCost.signum() > 0 && cost.signum() <= 0) throw new EcoException("invalid-amount");
            if (Sql.count(tx, "SELECT COUNT(*) FROM companies WHERE ceo=? AND active=1", id.toString()) >= max) {
                throw new EcoException("company-limit", max);
            }
            if (Sql.count(tx, "SELECT COUNT(*) FROM companies WHERE ticker=? OR " + tx.dialect().lower("name") + "=" + tx.dialect().lower("?"), t, cleanName) > 0) {
                throw new EcoException("company-exists");
            }
            String cid = t.toLowerCase(java.util.Locale.ROOT);
            if (cost.signum() > 0) {
                Ledger.transferLinked(tx, Acct.player(id), Acct.TREASURY, cur, cost,
                        "COMPANY_CREATE", cleanName, operationId);
            }
            Sql.exec(tx, "INSERT INTO companies(id,name,ticker,industry,description,kind,ceo,currency,total_shares,price,prev_price,created,icon) VALUES(?,?,?,?,?,'PLAYER',?,?,?,?,?,?,?)",
                    cid, cleanName, t, "General", "", id, cur, shares, price, price, Sql.now(tx), "GOLD_BLOCK");
            Sql.exec(tx, "INSERT INTO company_members(company,uuid,name,role,flags,hired) VALUES(?,?,?,'CEO',?,?)",
                    cid, id, pname, CompanyModels.defaultFlags("CEO"), Sql.now(tx));
            Sql.exec(tx, "INSERT INTO holdings(owner,company,shares,avg_cost) VALUES(?,?,?,?)", id, cid, shares, price);
            OperationStore.complete(tx, operationId, cid);
            tx.afterCommit(() -> cacheCurrency(cid, cur));
            ClusterEvents.publish(tx, pl, "COMPANY_CACHE_RELOAD", "");
            return cid;
        });
    }

    /** Default (server-owned) companies from config, created once. Startup only. */
    public void seedDefaults() throws Exception {
        List<Map<?, ?>> defs = pl.getConfig().getMapList("companies.defaults");
        boolean[] cacheChanged = {false};
        pl.db().tx(tx -> {
            ClusterNodeStore.lockBootstrap(tx);
            for (Map<?, ?> d : defs) {
                String id = String.valueOf(d.get("id")).trim().toLowerCase(java.util.Locale.ROOT);
                final String ticker = String.valueOf(d.get("ticker")).trim().toUpperCase(java.util.Locale.ROOT);
                final String name = String.valueOf(d.get("name")).trim();
                String[] existing = Sql.one(tx, "SELECT kind,currency FROM companies WHERE id=?",
                        rs -> new String[]{rs.getString(1), rs.getString(2)}, id);
                if (existing != null) {
                    if ("DEFAULT".equals(existing[0]) && d.get("products") instanceof List<?> existingProducts) {
                        for (Object productDef : existingProducts) {
                            if (!(productDef instanceof Map<?, ?> pm)) continue;
                            try {
                                Material material = Material.matchMaterial(String.valueOf(pm.get("material")));
                                if (material == null) continue;
                                BigDecimal rawSalePrice = new BigDecimal(String.valueOf(pm.get("price") == null ? "1" : pm.get("price")));
                                BigDecimal salePrice = Money.scale(existing[1], rawSalePrice);
                                BigDecimal rawCost = new BigDecimal(String.valueOf(
                                        pm.get("produce-cost") == null ? rawSalePrice.toPlainString() : pm.get("produce-cost")));
                                BigDecimal produceCost = Money.scale(existing[1], rawCost);
                                if (rawSalePrice.signum() <= 0 || salePrice.signum() <= 0 || rawCost.signum() < 0
                                        || rawCost.signum() > 0 && produceCost.signum() <= 0) continue;
                                for (Product product : Sql.list(tx,
                                        "SELECT * FROM company_products WHERE company=? AND kind='PRODUCT' AND material=?",
                                        CompanyModels::product, id, material.name())) {
                                    if (!product.stockCostKnown()) {
                                        long nonOpening = Sql.count(tx,
                                                "SELECT COUNT(*) FROM company_inventory_ledger WHERE product_id=? "
                                                        + "AND NOT(kind='CONTRIBUTION' AND ts=0)", product.id());
                                        if (nonOpening == 0) {
                                            BigDecimal openingCost = Money.scale(existing[1],
                                                    produceCost.multiply(BigDecimal.valueOf(Math.max(0, product.stock()))));
                                            Sql.exec(tx, "UPDATE company_products SET produce_cost=?,stock_cost=?,stock_cost_known=1,last_produce=? "
                                                            + "WHERE id=? AND stock_cost_known=0",
                                                    produceCost, openingCost, Sql.now(tx), product.id());
                                            Sql.exec(tx, "UPDATE company_inventory_ledger SET total_cost=? "
                                                            + "WHERE product_id=? AND kind='CONTRIBUTION' AND ts=0",
                                                    openingCost, product.id());
                                        } else {
                                            // Keep legacy stock unvalued; its sales cannot create dividend-eligible profit.
                                            Sql.exec(tx, "UPDATE company_products SET produce_cost=? WHERE id=?",
                                                    produceCost, product.id());
                                        }
                                    } else {
                                        Sql.exec(tx, "UPDATE company_products SET produce_cost=? WHERE id=?",
                                                produceCost, product.id());
                                    }
                                }
                            } catch (RuntimeException invalidCost) {
                                pl.getLogger().warning("Costo de producción predeterminado inválido para " + id + ": "
                                        + invalidCost.getMessage());
                            }
                        }
                    }
                    continue;
                }
                if (Sql.count(tx, "SELECT COUNT(*) FROM companies WHERE ticker=? OR " + tx.dialect().lower("name") + "=" + tx.dialect().lower("?"),
                        ticker, name) > 0) continue;

                final String cur = pl.currencies().defId();
                final String industry = String.valueOf(d.get("industry") == null ? "General" : d.get("industry"));
                final String description = String.valueOf(d.get("description") == null ? "" : d.get("description"));
                final String icon = d.get("icon") == null ? "GOLD_BLOCK" : String.valueOf(d.get("icon"));
                final int shares;
                final BigDecimal price;
                final BigDecimal capital;
                final BigDecimal div;
                try {
                    if (d.get("id") == null || d.get("ticker") == null || d.get("name") == null
                            || !id.matches("[a-z0-9_-]{1,64}") || !ticker.matches("[A-Z]{2,5}")
                            || name.isBlank() || name.length() < 3 || name.length() > 32) {
                        throw new IllegalArgumentException("invalid identity");
                    }
                    shares = d.get("shares") == null ? 1000 : Integer.parseInt(String.valueOf(d.get("shares")));
                    BigDecimal rawPrice = new BigDecimal(String.valueOf(d.get("price") == null ? "10" : d.get("price")));
                    BigDecimal rawCapital = new BigDecimal(String.valueOf(d.get("capital") == null ? "10000" : d.get("capital")));
                    capital = Money.scale(cur, rawCapital);
                    price = Money.scale(cur, rawPrice);
                    div = new BigDecimal(String.valueOf(d.get("auto-dividend-percent") == null ? "0" : d.get("auto-dividend-percent")));
                    if (shares <= 0 || rawPrice.signum() <= 0 || price.signum() <= 0
                            || rawCapital.signum() < 0 || rawCapital.signum() > 0 && capital.signum() <= 0
                            || div.signum() < 0 || div.compareTo(BigDecimal.valueOf(100)) > 0) {
                        throw new IllegalArgumentException("invalid financial defaults");
                    }
                } catch (RuntimeException invalid) {
                    pl.getLogger().warning("Se omitió la empresa predeterminada '" + id + "': " + invalid.getMessage());
                    continue;
                }

                Sql.exec(tx, "INSERT INTO companies(id,name,ticker,industry,description,kind,ceo,currency,total_shares,price,prev_price,listed,ipo_remaining,ipo_price,auto_div_pct,created,icon) VALUES(?,?,?,?,?,'DEFAULT','',?,?,?,?,1,?,?,?,?,?)",
                        id, name, ticker, industry, description, cur, shares, price, price, shares, price, div,
                        Sql.now(tx), icon);
                cacheChanged[0] = true;
                if (capital.signum() > 0) {
                    Ledger.transfer(tx, Acct.SYSTEM, Acct.company(id), cur, capital, "COMPANY_CAPITAL", id);
                    book(tx, id, "CAPITAL", capital, "capital inicial");
                }

                Object prods = d.get("products");
                if (prods instanceof List<?> productDefs) {
                    for (Object productDef : productDefs) {
                        if (!(productDef instanceof Map<?, ?> pm)) continue;
                        try {
                            Material material = Material.matchMaterial(String.valueOf(pm.get("material")));
                            if (material == null) continue;
                            int produceAmount = pm.get("produce-amount") == null ? 0
                                    : Integer.parseInt(String.valueOf(pm.get("produce-amount")));
                            int produceInterval = pm.get("produce-interval-min") == null ? 0
                                    : Integer.parseInt(String.valueOf(pm.get("produce-interval-min")));
                            int produceCap = pm.get("produce-cap") == null ? 0
                                    : Integer.parseInt(String.valueOf(pm.get("produce-cap")));
                            int stock = pm.get("stock") == null ? 0 : Integer.parseInt(String.valueOf(pm.get("stock")));
                            BigDecimal rawProductPrice = new BigDecimal(String.valueOf(pm.get("price") == null ? "1" : pm.get("price")));
                            BigDecimal productPrice = Money.scale(cur, rawProductPrice);
                            BigDecimal rawProduceCost = new BigDecimal(String.valueOf(
                                    pm.get("produce-cost") == null ? rawProductPrice.toPlainString() : pm.get("produce-cost")));
                            BigDecimal produceCost = Money.scale(cur, rawProduceCost);
                            if (stock < 0 || stock > 1_000_000 || produceAmount < 0 || produceInterval < 0
                                    || produceCap < 0 || rawProductPrice.signum() <= 0 || productPrice.signum() <= 0
                                    || rawProduceCost.signum() < 0 || rawProduceCost.signum() > 0 && produceCost.signum() <= 0) {
                                throw new IllegalArgumentException("invalid product defaults");
                            }
                            BigDecimal initialStockCost = Money.scale(cur, produceCost.multiply(BigDecimal.valueOf(stock)));
                            long productId = Sql.insert(tx,
                                    "INSERT INTO company_products(company,kind,name,material,price,stock,stock_cost,stock_cost_known,description,produce_amount,produce_interval_min,produce_cap,produce_cost,last_produce) "
                                            + "VALUES(?,'PRODUCT',?,?,?,?,?,1,?,?,?,?,?,?)",
                                    id, Inv.pretty(material), material.name(), productPrice, stock, initialStockCost, "",
                                    produceAmount, produceInterval, produceCap, produceCost, Sql.now(tx));
                            if (stock > 0) inventoryBook(tx, id, productId, "CONTRIBUTION", stock, initialStockCost, null);
                        } catch (RuntimeException invalidProduct) {
                            pl.getLogger().warning("Se omitió un producto predeterminado de '" + id + "': " + invalidProduct.getMessage());
                        }
                    }
                }
            }
            if (cacheChanged[0]) ClusterEvents.publish(tx, pl, "COMPANY_CACHE_RELOAD", "");
            return null;
        }).get();
        reloadCurrencyCache().get();
    }

    public CompletableFuture<Void> disband(Player p, String id, boolean admin) {
        if (p == null || id == null || id.isBlank()) {
            return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        }
        String operationId = "company-disband:" + p.getUniqueId() + ":" + id;
        return disband(p, id, admin, operationId);
    }

    public CompletableFuture<Void> disband(Player p, String id, boolean admin, String operationId) {
        if (p == null || id == null || id.isBlank() || id.length() > 64
                || operationId == null || operationId.isBlank() || operationId.length() > 120) {
            return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        }
        boolean adminAllowed = authorizedAdmin(p, admin);
        UUID u = p.getUniqueId();
        String actor = p.getName();
        return pl.db().tx(tx -> {
            String fingerprint = OperationStore.fingerprint("COMPANY_DISBAND", u.toString(), id, Boolean.toString(adminAllowed));
            if (!OperationStore.begin(tx, operationId, "COMPANY_DISBAND", fingerprint)) return null;
            Company c = load(tx, id);
            if (!adminAllowed && !c.ceo().equals(u.toString())) throw new EcoException("no-permission");
            if (c.isDefault() && !adminAllowed) throw new EcoException("no-permission");
            long outside = Sql.count(tx, "SELECT COUNT(*) FROM holdings WHERE company=? AND shares>0 AND owner<>?", id, c.ceo());
            long orders = Sql.count(tx, "SELECT COUNT(*) FROM stock_orders WHERE product=? AND state='OPEN'", id);
            // Never strand escrowed money or reserved shares, even during an administrator-forced closure.
            if (orders > 0) throw new EcoException("company-has-shareholders");
            if (!adminAllowed && (outside > 0
                    || c.ipoRemaining() > 0 && c.listed() && c.ipoRemaining() < c.totalShares())) {
                throw new EcoException("company-has-shareholders");
            }
            BigDecimal balance = Ledger.bal(tx, Acct.company(id), c.currency());
            if (balance.signum() < 0) throw new EcoException("company-insufficient");
            if (balance.signum() > 0) {
                List<String[]> holders = Sql.list(tx,
                        "SELECT owner,shares FROM holdings WHERE company=? AND shares>0 ORDER BY owner",
                        rs -> new String[]{rs.getString(1), rs.getString(2)}, id);
                BigDecimal totalHeld = BigDecimal.ZERO;
                for (String[] holder : holders) totalHeld = totalHeld.add(new BigDecimal(holder[1]));

                BigDecimal distributed = BigDecimal.ZERO;
                if (totalHeld.signum() > 0) {
                    int scale = Math.max(16, pl.currencies().getOrDefault(c.currency()).decimals() + 8);
                    for (String[] holder : holders) {
                        BigDecimal payout = Money.scale(c.currency(), balance
                                .multiply(new BigDecimal(holder[1]))
                                .divide(totalHeld, scale, RoundingMode.DOWN));
                        if (payout.signum() <= 0) continue;
                        String payoutId = "company-close:" + OperationStore.fingerprint(operationId, holder[0]).substring(0, 40);
                        Ledger.transferOnce(tx, Acct.company(id), Acct.player(holder[0]), c.currency(), payout,
                                "COMPANY_CLOSE", "Liquidación de " + c.name(), payoutId);
                        distributed = distributed.add(payout);
                    }
                }
                // Currency rounding dust, or the full balance when there are no holders, goes to the CEO/Treasury.
                BigDecimal remainder = balance.subtract(distributed);
                if (remainder.signum() > 0) {
                    Acct destination = c.ceo().isEmpty() ? Acct.TREASURY : Acct.player(c.ceo());
                    String payoutId = "company-close:" + OperationStore.fingerprint(operationId, destination.type(), destination.id()).substring(0, 40);
                    Ledger.transferOnce(tx, Acct.company(id), destination, c.currency(), remainder,
                            "COMPANY_CLOSE", "Remanente de liquidación de " + c.name(), payoutId);
                }
                book(tx, id, "CLOSURE", balance.negate(), "liquidación distribuida a accionistas y cierre");
            }
            int closed = Sql.exec(tx, "UPDATE companies SET active=0, listed=0 WHERE id=? AND active=1", id);
            if (closed != 1) throw new EcoException("company-gone");
            // Stop scheduled Treasury payments to an account that has just been closed.
            Sql.exec(tx, "UPDATE subsidies SET active=0 WHERE target_type='COMPANY' AND target_id=? AND active=1", id);
            Sql.exec(tx, "DELETE FROM company_members WHERE company=?", id);
            UUID inventoryRecipient = "PLAYER".equals(c.kind()) && !c.ceo().isEmpty()
                    ? UUID.fromString(c.ceo()) : null;
            for (Product product : Sql.list(tx,
                    "SELECT * FROM company_products WHERE company=? AND active=1 AND kind='PRODUCT'",
                    CompanyModels::product, id)) {
                if (product.stock() < 0 || (product.stockCostKnown()
                        ? product.stockCost().signum() < 0 : product.stockCost().signum() != 0)) {
                    throw new EcoException("invalid-amount");
                }
                if (inventoryRecipient != null && product.stock() > 0) {
                    Mailbox.add(tx, inventoryRecipient, Inv.decodeOr(product.itemData(), product.material()),
                            product.stock(), "company-disband");
                }
                BigDecimal removedCost = product.stockCostKnown() ? product.stockCost() : BigDecimal.ZERO;
                // Inventory ledger rows represent unit movements and require a positive quantity.
                // A zero-stock residual cost can still be cleared from distributable profit below,
                // but must not create an invalid zero-quantity movement.
                if (product.stock() > 0) {
                    inventoryBook(tx, id, product.id(), "TRANSFER_OUT",
                            product.stock(), removedCost.negate(), null);
                }
                if (removedCost.signum() > 0) {
                    adjustDistributableProfit(tx, id, removedCost.negate());
                }
            }
            Sql.exec(tx, "UPDATE company_products SET active=0,stock=0,stock_cost='0',stock_cost_known=1 WHERE company=?", id);
            Audit.log(tx, actor, "company.disband", id, c.name());
            OperationStore.complete(tx, operationId, "disbanded");
            ClusterEvents.publish(tx, pl, "COMPANY_CACHE_RELOAD", "");
            tx.afterCommit(() -> { synchronized (currencyOf) { currencyOf.remove(id); } });
            return null;
        });
    }

    // ---------- money ----------
    public CompletableFuture<Void> deposit(Player p, String id, BigDecimal amt, boolean admin) {
        return deposit(p, id, amt, admin, UUID.randomUUID().toString());
    }

    public CompletableFuture<Void> deposit(Player p, String id, BigDecimal amt, boolean admin, String operationId) {
        if (p == null || id == null || amt == null || amt.signum() <= 0
                || operationId == null || operationId.isBlank() || operationId.length() > 64) {
            return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        }
        boolean adminAllowed = authorizedAdmin(p, admin);
        UUID u = p.getUniqueId();
        String actor = p.getName();
        return pl.db().tx(tx -> {
            String fingerprint = OperationStore.fingerprint("COMPANY_DEPOSIT", u.toString(), id,
                    amt.stripTrailingZeros().toPlainString(), Boolean.toString(adminAllowed));
            if (!OperationStore.begin(tx, operationId, "COMPANY_DEPOSIT", fingerprint)) return null;
            Company c = load(tx, id);
            need(tx, id, u, null, adminAllowed);
            Ledger.transferLinked(tx, Acct.player(u), Acct.company(id), c.currency(), amt,
                    "COMPANY_DEPOSIT", c.name(), operationId);
            book(tx, id, "DEPOSIT", Money.scale(c.currency(), amt), actor);
            OperationStore.complete(tx, operationId, "deposited");
            return null;
        });
    }

    public CompletableFuture<Void> withdraw(Player p, String id, BigDecimal amt, boolean admin) {
        return withdraw(p, id, amt, admin, UUID.randomUUID().toString());
    }

    public CompletableFuture<Void> withdraw(Player p, String id, BigDecimal amt, boolean admin, String operationId) {
        if (p == null || id == null || amt == null || amt.signum() <= 0
                || operationId == null || operationId.isBlank() || operationId.length() > 64) {
            return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        }
        boolean adminAllowed = authorizedAdmin(p, admin);
        UUID u = p.getUniqueId();
        String actor = p.getName();
        return pl.db().tx(tx -> {
            String fingerprint = OperationStore.fingerprint("COMPANY_WITHDRAW", u.toString(), id,
                    amt.stripTrailingZeros().toPlainString(), Boolean.toString(adminAllowed));
            if (!OperationStore.begin(tx, operationId, "COMPANY_WITHDRAW", fingerprint)) return null;
            Company c = load(tx, id);
            need(tx, id, u, "FINANCE", adminAllowed);
            BigDecimal scaledAmount = Money.scale(c.currency(), amt);
            if (scaledAmount.signum() <= 0) throw new EcoException("invalid-amount");
            if (!adminAllowed) {
                String profitRaw = Sql.one(tx, "SELECT distributable_profit FROM companies WHERE id=?",
                        rs -> rs.getString(1), id);
                BigDecimal profit = profitRaw == null ? BigDecimal.ZERO : new BigDecimal(profitRaw);
                if (profit.compareTo(scaledAmount) < 0) throw new EcoException("company-profit-insufficient");
            }
            Ledger.transferLinked(tx, Acct.company(id), Acct.player(u), c.currency(), scaledAmount,
                    "COMPANY_WITHDRAW", c.name(), operationId);
            book(tx, id, "WITHDRAW", scaledAmount.negate(), actor);
            consumeDistributableProfit(tx, id, scaledAmount);
            OperationStore.complete(tx, operationId, "withdrawn");
            return null;
        });
    }

    // ---------- staff ----------
    public CompletableFuture<Void> hire(Player p, String id, String target, String role, BigDecimal salary, boolean admin) {
        if (p == null) return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        boolean adminAllowed = authorizedAdmin(p, admin);
        UUID u = p.getUniqueId();
        int maxMembers = Math.max(1, pl.getConfig().getInt("companies.max-members", 50));
        return pl.db().tx(tx -> {
            Company c = load(tx, id);
            Member me = need(tx, id, u, "HIRE", adminAllowed);
            if (!List.of("MEMBER", "DIRECTOR").contains(role)) throw new EcoException("invalid-number");
            if (role.equals("DIRECTOR") && !me.role().equals("CEO") && !adminAllowed) throw new EcoException("no-permission");
            if (salary == null || salary.signum() < 0) throw new EcoException("invalid-amount");
            Players.Ref r = Players.require(tx, target);
            if (Sql.count(tx, "SELECT COUNT(*) FROM company_members WHERE company=? AND uuid=?", id, r.uuid().toString()) > 0) throw new EcoException("company-already-member");
            if (Sql.count(tx, "SELECT COUNT(*) FROM company_members WHERE company=?", id) >= maxMembers) throw new EcoException("company-full");
            Sql.exec(tx, "INSERT INTO company_members(company,uuid,name,role,salary,flags,hired) VALUES(?,?,?,?,?,?,?)", id, r.uuid(), r.name(), role, Money.scale(c.currency(), salary), CompanyModels.defaultFlags(role), Sql.now(tx));
            tx.afterCommit(() -> { Player tp = Bukkit.getPlayer(r.uuid()); if (tp != null) Msg.send(tp, "company-hired", c.name(), role); });
            return null;
        });
    }

    public CompletableFuture<Void> fire(Player p, String id, String memberUuid, boolean admin) {
        if (p == null) return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        boolean adminAllowed = authorizedAdmin(p, admin);
        UUID u = p.getUniqueId();
        return pl.db().tx(tx -> {
            Member me = need(tx, id, u, "FIRE", adminAllowed);
            Member t = Sql.one(tx, "SELECT * FROM company_members WHERE company=? AND uuid=?", CompanyModels::member, id, memberUuid);
            if (t == null) return null;
            if (t.role().equals("CEO")) throw new EcoException("company-ceo-fixed");
            if (t.role().equals("DIRECTOR") && !me.role().equals("CEO") && !adminAllowed) throw new EcoException("no-permission");
            Sql.exec(tx, "DELETE FROM company_members WHERE company=? AND uuid=?", id, memberUuid);
            return null;
        });
    }

    public CompletableFuture<Void> setSalary(Player p, String id, String memberUuid, BigDecimal salary, boolean admin) {
        if (p == null) return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        boolean adminAllowed = authorizedAdmin(p, admin);
        UUID u = p.getUniqueId();
        return pl.db().tx(tx -> {
            Company c = load(tx, id);
            need(tx, id, u, "SALARY", adminAllowed);
            if (salary.signum() < 0) throw new EcoException("invalid-amount");
            Sql.exec(tx, "UPDATE company_members SET salary=? WHERE company=? AND uuid=?", Money.scale(c.currency(), salary), id, memberUuid);
            return null;
        });
    }

    public CompletableFuture<Void> setRole(Player p, String id, String memberUuid, String role, boolean admin) {
        if (p == null) return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        boolean adminAllowed = authorizedAdmin(p, admin);
        UUID u = p.getUniqueId();
        return pl.db().tx(tx -> {
            Member me = need(tx, id, u, null, adminAllowed);
            if (!me.role().equals("CEO") && !adminAllowed) throw new EcoException("no-permission");
            if (!List.of("MEMBER", "DIRECTOR", "CEO").contains(role)) throw new EcoException("invalid-number");
            Company c = load(tx, id);
            if (memberUuid.equals(c.ceo())) throw new EcoException("company-ceo-fixed");
            Member target = Sql.one(tx, "SELECT * FROM company_members WHERE company=? AND uuid=?", CompanyModels::member, id, memberUuid);
            if (target == null) throw new EcoException("player-not-found", memberUuid);
            if (role.equals("CEO")) {
                if (!c.ceo().isEmpty()) {
                    Sql.exec(tx, "UPDATE company_members SET role='DIRECTOR', flags=? WHERE company=? AND uuid=?", CompanyModels.defaultFlags("DIRECTOR"), id, c.ceo());
                }
                Sql.exec(tx, "UPDATE company_members SET role='CEO', flags=? WHERE company=? AND uuid=?", CompanyModels.defaultFlags("CEO"), id, memberUuid);
                Sql.exec(tx, "UPDATE companies SET ceo=? WHERE id=?", memberUuid, id);
            } else {
                Sql.exec(tx, "UPDATE company_members SET role=?, flags=? WHERE company=? AND uuid=?", role, CompanyModels.defaultFlags(role), id, memberUuid);
            }
            return null;
        });
    }

    public CompletableFuture<Void> toggleFlag(Player p, String id, String memberUuid, String flag, boolean admin) {
        if (p == null) return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        boolean adminAllowed = authorizedAdmin(p, admin);
        UUID u = p.getUniqueId();
        return pl.db().tx(tx -> {
            Member me = need(tx, id, u, null, adminAllowed);
            if (!me.role().equals("CEO") && !adminAllowed) throw new EcoException("no-permission");
            Member t = Sql.one(tx, "SELECT * FROM company_members WHERE company=? AND uuid=?", CompanyModels::member, id, memberUuid);
            if (t == null || t.role().equals("CEO")) return null;
            List<String> fl = new ArrayList<>();
            for (String f : t.flags().split(",")) if (!f.isBlank()) fl.add(f.trim());
            if (!fl.remove(flag)) fl.add(flag);
            Sql.exec(tx, "UPDATE company_members SET flags=? WHERE company=? AND uuid=?", String.join(",", fl), id, memberUuid);
            return null;
        });
    }

    // ---------- products ----------
    public CompletableFuture<Long> addProduct(Player p, String id, String kind, String name, ItemStack tmpl,
                                                  int stock, BigDecimal price, String command, boolean admin) {
        return addProduct(p, id, kind, name, tmpl, stock, price, command, BigDecimal.ZERO, admin);
    }

    /** Inventory with a positive unit cost is purchased by the company from its contributor. */
    public CompletableFuture<Long> addProduct(Player p, String id, String kind, String name, ItemStack tmpl,
                                               int stock, BigDecimal price, String command,
                                               BigDecimal unitCost, boolean admin) {
        if (p == null) return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        boolean adminAllowed = authorizedAdmin(p, admin);
        UUID u = p.getUniqueId();
        String actor = p.getName();
        boolean canCreateCommands = p.hasPermission("sourceeconomy.company.admin");
        if (!"PRODUCT".equals(kind) && !"SERVICE".equals(kind)) return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        if (name == null || name.isBlank() || name.length() > 64) return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        if (stock < 0 || stock > 1_000_000 || unitCost == null || unitCost.signum() < 0) {
            return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        }
        if (tmpl == null && "PRODUCT".equals(kind)) return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        if ("SERVICE".equals(kind) && (tmpl != null || command == null || command.isBlank() || command.length() > 256
                || unitCost.signum() > 0)) {
            return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        }
        if ("PRODUCT".equals(kind) && stock == 0 && unitCost.signum() > 0) {
            return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        }
        if (price == null || price.signum() <= 0) return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        final ItemOperation operation;
        if (tmpl != null && stock > 0) {
            try {
                operation = Mailbox.prepareRemoval(p, tmpl, stock, "company-product-stock");
            } catch (RuntimeException | LinkageError error) {
                return CompletableFuture.failedFuture(error);
            }
        } else operation = null;
        String data = operation != null ? operation.itemData() : (tmpl == null ? null : Inv.encode(tmpl));
        ItemStack normalized = tmpl == null ? null : tmpl.clone();
        if (normalized != null) normalized.setAmount(1);
        String mat = normalized == null ? null : normalized.getType().name();
        int maxProducts = Math.max(1, Math.min(500, pl.getConfig().getInt("companies.max-products", 100)));
        CompletableFuture<Long> f = pl.db().tx(tx -> {
            Company company = load(tx, id);
            BigDecimal scaledPrice = Money.scale(company.currency(), price);
            if (scaledPrice.signum() <= 0) throw new EcoException("invalid-amount");
            Member manager = need(tx, id, u, "PRODUCTS", adminAllowed);
            if (Sql.count(tx, "SELECT COUNT(*) FROM company_products WHERE company=? AND active=1", id) >= maxProducts) {
                throw new EcoException("company-full");
            }
            if (command != null && !command.isBlank() && (!canCreateCommands || !"SERVICE".equals(kind))) {
                throw new EcoException("no-permission");
            }
            BigDecimal totalCost = stock > 0
                    ? Money.scale(company.currency(), unitCost.multiply(BigDecimal.valueOf(stock))) : BigDecimal.ZERO;
            if (unitCost.signum() > 0 && totalCost.signum() <= 0) throw new EcoException("invalid-amount");
            if (totalCost.signum() > 0) {
                if (!manager.role().equals("CEO") && !adminAllowed) throw new EcoException("no-permission");
                String purchaseId = "company-inventory:" + OperationStore.fingerprint(operation.operationId()).substring(0, 40);
                Ledger.transferOnce(tx, Acct.company(id), Acct.player(u), company.currency(), totalCost,
                        "COMPANY_INVENTORY_PURCHASE", company.name() + ": " + name + " x" + stock, purchaseId);
                book(tx, id, "INVENTORY_PURCHASE", totalCost.negate(), actor + ": " + name + " x" + stock);
            }
            long productId = Sql.insert(tx,
                    "INSERT INTO company_products(company,kind,name,item_data,material,price,stock,stock_cost,stock_cost_known,description,command,last_produce) "
                            + "VALUES(?,?,?,?,?,?,?,?,1,?,?,?)",
                    id, kind, name, data, mat, scaledPrice,
                    kind.equals("SERVICE") ? -1 : stock, totalCost, "", command, Sql.now(tx));
            if (stock > 0) inventoryBook(tx, id, productId,
                    totalCost.signum() > 0 ? "PURCHASE" : "CONTRIBUTION",
                    stock, totalCost, operation == null ? null : operation.operationId());
            if (operation != null) Mailbox.commitItemOperation(tx, operation);
            return productId;
        });
        if (operation != null) f.whenComplete((r, t) -> { if (t != null) Mailbox.refundItemOperation(operation); });
        return f;
    }

    /** Reserves stock deposits durably before updating the company inventory. */
    public CompletableFuture<Void> addStock(Player p, long productId, ItemStack template, int qty, boolean admin) {
        return addStock(p, productId, template, qty, BigDecimal.ZERO, admin);
    }

    public CompletableFuture<Void> addStock(Player p, long productId, ItemStack template, int qty,
                                              BigDecimal unitCost, boolean admin) {
        if (p == null) return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        boolean adminAllowed = authorizedAdmin(p, admin);
        UUID u = p.getUniqueId();
        String actor = p.getName();
        if (qty <= 0 || qty > 100_000 || template == null || unitCost == null || unitCost.signum() < 0) {
            return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        }
        final ItemOperation operation;
        try {
            operation = Mailbox.prepareRemoval(p, template, qty, "company-stock");
        } catch (RuntimeException | LinkageError error) {
            return CompletableFuture.failedFuture(error);
        }
        CompletableFuture<Void> f = pl.db().tx(tx -> {
            Product pr = Sql.one(tx, "SELECT * FROM company_products WHERE id=?", CompanyModels::product, productId);
            if (pr == null || !pr.active()) throw new EcoException("product-gone");
            Company company = load(tx, pr.company());
            Member manager = need(tx, pr.company(), u, "PRODUCTS", adminAllowed);
            if (!"PRODUCT".equals(pr.kind()) || !operation.itemData().equals(pr.itemData())) {
                throw new EcoException("invalid-amount");
            }
            if (pr.stockCostKnown() ? pr.stockCost().signum() < 0 : pr.stockCost().signum() != 0) {
                throw new EcoException("invalid-amount");
            }
            BigDecimal totalCost = Money.scale(company.currency(), unitCost.multiply(BigDecimal.valueOf(qty)));
            if (unitCost.signum() > 0 && totalCost.signum() <= 0) throw new EcoException("invalid-amount");
            if (!pr.stockCostKnown() && pr.stock() > 0 && totalCost.signum() > 0) {
                throw new EcoException("invalid-amount");
            }
            if (totalCost.signum() > 0) {
                if (!manager.role().equals("CEO") && !adminAllowed) throw new EcoException("no-permission");
                String purchaseId = "company-inventory:" + OperationStore.fingerprint(operation.operationId()).substring(0, 40);
                Ledger.transferOnce(tx, Acct.company(pr.company()), Acct.player(u), company.currency(), totalCost,
                        "COMPANY_INVENTORY_PURCHASE", company.name() + ": " + pr.name() + " x" + qty, purchaseId);
                book(tx, pr.company(), "INVENTORY_PURCHASE", totalCost.negate(), actor + ": " + pr.name() + " x" + qty);
            }
            boolean nextCostKnown = pr.stockCostKnown() || pr.stock() == 0;
            BigDecimal baseCost = pr.stockCostKnown() ? pr.stockCost() : BigDecimal.ZERO;
            BigDecimal nextCost = nextCostKnown
                    ? Money.scale(company.currency(), baseCost.add(totalCost)) : BigDecimal.ZERO;
            // Product.stock is read as a Java int; reject deposits that would overflow it or heal corrupt stock.
            long nextLastProduce = !pr.stockCostKnown() && nextCostKnown
                    ? Sql.now(tx) : pr.lastProduce();
            int changed = Sql.exec(tx,
                    "UPDATE company_products SET stock=stock+?,stock_cost=?,stock_cost_known=?,last_produce=? "
                            + "WHERE id=? AND active=1 AND stock>=0 AND stock<=? AND stock_cost=? AND stock_cost_known=?",
                    qty, nextCost, nextCostKnown ? 1 : 0, nextLastProduce,
                    productId, Integer.MAX_VALUE - qty, pr.stockCost().toPlainString(), pr.stockCostKnown() ? 1 : 0);
            if (changed != 1) throw new EcoException("invalid-amount");
            inventoryBook(tx, pr.company(), productId,
                    totalCost.signum() > 0 ? "PURCHASE" : "CONTRIBUTION",
                    qty, totalCost, operation.operationId());
            Mailbox.commitItemOperation(tx, operation);
            return null;
        });
        f.whenComplete((r, t) -> { if (t != null) Mailbox.refundItemOperation(operation); });
        return f;
    }

    public record BuyResult(BigDecimal total, String currency, String name) {}

    public CompletableFuture<BuyResult> buy(Player p, long productId, int qty) {
        return buy(p, productId, qty, UUID.randomUUID().toString());
    }

    public CompletableFuture<BuyResult> buy(Player p, long productId, int qty, String operationId) {
        if (p == null || operationId == null || operationId.isBlank() || operationId.length() > 64) {
            return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        }
        UUID id = p.getUniqueId();
        String pname = p.getName();
        BigDecimal corp = Money.dec(pl.getConfig().getString("companies.corporate-tax-percent", "5"), BigDecimal.ZERO)
                .max(BigDecimal.ZERO).min(BigDecimal.valueOf(100));
        return pl.db().tx(tx -> {
            String fingerprint = OperationStore.fingerprint("COMPANY_PRODUCT_BUY", id.toString(),
                    Long.toString(productId), Integer.toString(qty));
            if (!OperationStore.begin(tx, operationId, "COMPANY_PRODUCT_BUY", fingerprint)) {
                String stored = OperationStore.result(tx, operationId);
                if (stored == null) throw new EcoException("operation-incomplete");
                String[] fields = stored.split("\\|", 3);
                if (fields.length != 3) throw new EcoException("operation-incomplete");
                try {
                    String productName = new String(java.util.Base64.getUrlDecoder().decode(fields[2]),
                            java.nio.charset.StandardCharsets.UTF_8);
                    return new BuyResult(new BigDecimal(fields[0]), fields[1], productName);
                } catch (RuntimeException invalid) {
                    throw new EcoException("operation-incomplete");
                }
            }
            if (qty <= 0 || qty > 100000) throw new EcoException("invalid-amount");
            Product pr = Sql.one(tx, "SELECT * FROM company_products WHERE id=?", CompanyModels::product, productId);
            if (pr == null || !pr.active()) throw new EcoException("product-gone");
            if (!"PRODUCT".equals(pr.kind()) && !"SERVICE".equals(pr.kind())) throw new EcoException("product-gone");
            Company c = load(tx, pr.company());
            boolean item = "PRODUCT".equals(pr.kind());
            if (item && pr.stock() < qty) throw new EcoException("out-of-stock");
            BigDecimal cogs = BigDecimal.ZERO;
            boolean remainingCostKnown = pr.stockCostKnown();
            BigDecimal remainingStockCost = pr.stockCostKnown() ? pr.stockCost() : BigDecimal.ZERO;
            if (item) {
                if (!pr.stockCostKnown() && remainingStockCost.signum() != 0) throw new EcoException("invalid-amount");
                if (pr.stockCostKnown()) {
                    if (remainingStockCost.signum() < 0) throw new EcoException("invalid-amount");
                    if (qty == pr.stock()) {
                        cogs = remainingStockCost;
                    } else if (remainingStockCost.signum() > 0) {
                        int costScale = Math.max(16, pl.currencies().getOrDefault(c.currency()).decimals() + 8);
                        cogs = Money.scale(c.currency(), remainingStockCost.multiply(BigDecimal.valueOf(qty))
                                .divide(BigDecimal.valueOf(pr.stock()), costScale, RoundingMode.HALF_UP));
                        if (cogs.compareTo(remainingStockCost) > 0) cogs = remainingStockCost;
                    }
                    remainingStockCost = Money.scale(c.currency(), remainingStockCost.subtract(cogs));
                } else if (qty == pr.stock()) {
                    // Once unknown legacy stock is exhausted, future deposits can establish a clean cost basis.
                    remainingCostKnown = true;
                    remainingStockCost = BigDecimal.ZERO;
                }
            }
            BigDecimal total = Money.scale(c.currency(), pr.price().multiply(BigDecimal.valueOf(qty)));
            if (pr.kind().equals("SERVICE") && pr.command() != null && qty > 64) throw new EcoException("invalid-amount");
            Ledger.Settlement st = Ledger.settleOnceResult(tx, Acct.player(id), Acct.company(c.id()),
                    c.currency(), total, corp, null, null, "COMPANY_SALE",
                    c.name() + ": " + pr.name() + " x" + qty, operationId + ":payment");
            // Keep the cash ledger gross-based; distinguish service revenue from product revenue.
            boolean recognizedProductProfit = item && pr.stockCostKnown();
            book(tx, c.id(), recognizedProductProfit ? "SALE" : item ? "UNVALUED_SALE" : "SERVICE_SALE",
                    st.gross(), pr.name() + " x" + qty + " (" + pname + ")");
            // Only physical product sales with a known cost basis are dividend-eligible.
            // All services remain excluded until fulfillment and external costs can be audited.
            if (recognizedProductProfit) {
                adjustDistributableProfit(tx, c.id(), st.net().subtract(cogs));
            }
            if (st.tax().add(st.commission()).signum() > 0) {
                String feeKind = recognizedProductProfit ? "TAX" : item ? "UNVALUED_FEE" : "SERVICE_FEE";
                book(tx, c.id(), feeKind, st.commission().add(st.tax()).negate(), "impuestos y comisiones");
            }
            if (item) {
                // Keep the stock deduction conditional even though the product was read in this transaction.
                long nextLastProduce = !pr.stockCostKnown() && remainingCostKnown
                        ? Sql.now(tx) : pr.lastProduce();
                int changed = Sql.exec(tx,
                        "UPDATE company_products SET stock=stock-?,stock_cost=?,stock_cost_known=?,last_produce=? "
                                + "WHERE id=? AND active=1 AND stock>=? AND stock_cost=? AND stock_cost_known=?",
                        qty, remainingStockCost, remainingCostKnown ? 1 : 0, nextLastProduce,
                        pr.id(), qty, pr.stockCost().toPlainString(), pr.stockCostKnown() ? 1 : 0);
                if (changed != 1) throw new EcoException("out-of-stock");
                inventoryBook(tx, c.id(), pr.id(), "COGS", qty, cogs.negate(), operationId);
                Mailbox.add(tx, id, Inv.decodeOr(pr.itemData(), pr.material()), qty,
                        "company:" + c.name(), operationId + ":item");
            } else if (pr.command() != null && !pr.command().isEmpty()) {
                for (int i = 1; i <= qty; i++) {
                    String deliveryCommand = pr.command().replace("%player%", pname)
                            .replace("%operation%", operationId + ":" + i);
                    Sql.exec(tx, "INSERT INTO company_service_deliveries(operation_id,sequence,player,command,state,attempts,next_attempt,last_error,created) "
                                    + "VALUES(?,?,?,?,'PENDING',0,0,'',?)",
                            operationId, i, id.toString(), deliveryCommand, Sql.now(tx));
                }
                // Delivery is durable with the purchase. The worker retries failed dispatches after restarts.
                tx.afterCommit(this::dispatchServiceDeliveries);
            }
            if (!c.ceo().isEmpty()) {
                UUID ceo = UUID.fromString(c.ceo());
                Notify.to(tx, ceo, "company-sale", c.name(), pr.name(), qty, Money.fmt(c.currency(), st.net()));
            }
            BuyResult result = new BuyResult(total, c.currency(), pr.name());
            String encodedName = java.util.Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(pr.name().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            OperationStore.complete(tx, operationId, total.toPlainString() + "|" + c.currency() + "|" + encodedName);
            return result;
        });
    }

    // ---------- durable command-service delivery ----------

    /**
     * Dispatches committed service purchases on the main thread. This is at-least-once:
     * a process crash after a command executes but before its receipt is saved can cause a retry.
     * Command-backed services should therefore be idempotent whenever the target plugin supports it.
     */
    public void dispatchServiceDeliveries() {
        if (!pl.isEnabled()) return;
        pl.db().tx(tx -> {
            long now = Sql.now(tx);
            long leaseUntil = now + 60_000L;
            long presenceCutoff = now - 120_000L;
            String serverId = pl.clusterServerId();
            List<ServiceDelivery> candidates = Sql.list(tx,
                    "SELECT d.id,d.player,d.command,d.attempts FROM company_service_deliveries d "
                            + "WHERE d.state='PENDING' AND d.next_attempt<=? AND (d.lease_until=0 OR d.lease_until<=?) "
                            + "AND NOT EXISTS (SELECT 1 FROM cluster_player_presence p WHERE p.player_uuid=d.player "
                            + "AND p.heartbeat_at>? AND p.server_id<>?) ORDER BY d.id LIMIT 20",
                    rs -> new ServiceDelivery(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getInt(4)),
                    now, now, presenceCutoff, serverId);
            List<ServiceDelivery> claimed = new ArrayList<>();
            for (ServiceDelivery candidate : candidates) {
                int changed = Sql.exec(tx,
                        "UPDATE company_service_deliveries SET lease_owner=?,lease_until=? "
                                + "WHERE id=? AND state='PENDING' AND next_attempt<=? "
                                + "AND (lease_until=0 OR lease_until<=?) "
                                + "AND NOT EXISTS (SELECT 1 FROM cluster_player_presence p "
                                + "WHERE p.player_uuid=company_service_deliveries.player "
                                + "AND p.heartbeat_at>? AND p.server_id<>?)",
                        serviceWorkerId, leaseUntil, candidate.id(), now, now, presenceCutoff, serverId);
                if (changed == 1) claimed.add(candidate);
            }
            return claimed;
        }).whenComplete((pending, error) -> {
            if (error != null) {
                pl.getLogger().log(java.util.logging.Level.WARNING,
                        "No se pudo reclamar la cola de servicios empresariales.", Db.unwrap(error));
                return;
            }
            Tasks.sync(() -> {
                if (!pl.isEnabled()) return;
                for (ServiceDelivery delivery : pending) dispatchServiceDelivery(delivery);
            });
        });
    }

    private void dispatchServiceDelivery(ServiceDelivery delivery) {
        if (!serviceDispatching.add(delivery.id())) return;
        String failure = null;
        try {
            if (!Bukkit.dispatchCommand(Bukkit.getConsoleSender(), delivery.command())) {
                failure = "command-not-handled";
            }
        } catch (RuntimeException | LinkageError dispatchError) {
            failure = dispatchError.getClass().getSimpleName() + ": " + String.valueOf(dispatchError.getMessage());
        }

        if (failure == null) {
            pl.db().tx(tx -> {
                long now = Sql.now(tx);
                return Sql.exec(tx,
                        "UPDATE company_service_deliveries SET state='DELIVERED',delivered_at=?,last_error='',"
                                + "lease_owner='',lease_until=0 "
                                + "WHERE id=? AND state='PENDING' AND lease_owner=? AND lease_until>=?",
                        now, delivery.id(), serviceWorkerId, now);
            }).whenComplete((changed, error) -> {
                serviceDispatching.remove(delivery.id());
                if (error != null) pl.getLogger().log(java.util.logging.Level.SEVERE,
                        "El comando de un servicio se ejecutó, pero no se pudo guardar su recibo. "
                                + "Puede repetirse al recuperar la cola. delivery=" + delivery.id(), Db.unwrap(error));
                else if (changed == 0) pl.getLogger().warning(
                        "El comando de servicio se ejecutó, pero perdió su lease antes de confirmar el recibo. delivery="
                                + delivery.id() + ". La entrega puede repetirse.");
            });
            return;
        }

        int attempts = delivery.attempts() + 1;
        long delay = Math.min(3_600_000L, 5_000L << Math.min(9, attempts - 1));
        String detail = failure.length() > 512 ? failure.substring(0, 512) : failure;
        pl.db().tx(tx -> {
            long now = Sql.now(tx);
            int changed = Sql.exec(tx,
                    "UPDATE company_service_deliveries SET attempts=?,next_attempt=?,last_error=?,"
                            + "lease_owner='',lease_until=0 "
                            + "WHERE id=? AND state='PENDING' AND lease_owner=? AND lease_until>=?",
                    attempts, now + delay, detail, delivery.id(), serviceWorkerId, now);
            if (changed == 1 && attempts == 1) {
                Notify.to(tx, UUID.fromString(delivery.player()), "company-service-pending");
            }
            return changed;
        }).whenComplete((changed, error) -> {
            serviceDispatching.remove(delivery.id());
            if (error != null) pl.getLogger().log(java.util.logging.Level.SEVERE,
                    "No se pudo registrar el fallo de entrega del servicio. delivery=" + delivery.id(), Db.unwrap(error));
            else if (changed == 1 && (attempts == 1 || attempts % 10 == 0)) pl.getLogger().warning(
                    "Servicio empresarial pendiente de entrega (intento " + attempts + ", delivery="
                            + delivery.id() + "): " + detail);
        });
    }

    // ---------- periodic jobs ----------
    public void produce() {
        pl.db().tx(tx -> {
            ClusterJobGuard guard = ClusterJobGuard.acquire(tx, pl, "company:production");
            if (guard == null) return null;
            try (guard) {
            long now = Sql.now(tx);
            for (Product pr : Sql.list(tx,
                    "SELECT * FROM company_products WHERE active=1 AND kind='PRODUCT' "
                            + "AND produce_interval_min>0 AND produce_amount>0",
                    CompanyModels::product)) {
                long due = pr.produceInterval() * 60_000L;
                if (pr.lastProduce() <= 0 || pr.lastProduce() > now) {
                    // Invalid timestamps must not grant a huge catch-up production burst.
                    Sql.exec(tx, "UPDATE company_products SET last_produce=? WHERE id=? AND active=1", now, pr.id());
                    continue;
                }
                if (pr.stock() < 0 || (pr.stockCostKnown()
                        ? pr.stockCost().signum() < 0 : pr.stockCost().signum() != 0)
                        || pr.produceCost().signum() < 0) {
                    pl.getLogger().warning("Stock o costo negativo en producto empresarial; producción pausada. product=" + pr.id());
                    continue;
                }
                if (!pr.stockCostKnown()) {
                    if (pr.stock() == 0) {
                        Sql.exec(tx, "UPDATE company_products SET stock_cost='0',stock_cost_known=1,last_produce=? "
                                        + "WHERE id=? AND active=1 AND stock=0 AND stock_cost_known=0",
                                now, pr.id());
                    }
                    continue; // Do not mix priced production into unvalued legacy stock.
                }
                long elapsed = now - pr.lastProduce();
                long cycles = elapsed / due;
                if (cycles <= 0) continue;
                long produced;
                try { produced = Math.multiplyExact(cycles, (long) pr.produceAmount()); }
                catch (ArithmeticException overflow) { produced = Long.MAX_VALUE; }
                long ns = produced > Integer.MAX_VALUE - (long) pr.stock()
                        ? Integer.MAX_VALUE : pr.stock() + produced;
                if (pr.produceCap() > 0) ns = Math.min(ns, Math.max(pr.produceCap(), pr.stock()));
                int actualAdded = (int) (ns - pr.stock());
                String currency = cur(pr.company());
                BigDecimal productionCost = Money.scale(currency,
                        pr.produceCost().multiply(BigDecimal.valueOf(actualAdded)));
                BigDecimal nextStockCost = Money.scale(currency, pr.stockCost().add(productionCost));
                int changed = Sql.exec(tx, "UPDATE company_products SET stock=?,stock_cost=?,last_produce=last_produce+? "
                                + "WHERE id=? AND active=1 AND kind='PRODUCT' AND stock=? AND stock_cost=? AND stock_cost_known=1 AND last_produce=?",
                        (int) ns, nextStockCost, cycles * due, pr.id(), pr.stock(),
                        pr.stockCost().toPlainString(), pr.lastProduce());
                if (changed == 1 && actualAdded > 0) {
                    inventoryBook(tx, pr.company(), pr.id(), "PRODUCTION", actualAdded, productionCost, null);
                }
            }
            return null;
            }
        });
    }

    public void payroll() {
        long intervalMinutes = Math.max(1L, Math.min(525_600L,
                pl.getConfig().getLong("companies.payroll-interval-minutes", 60L)));
        pl.db().tx(tx -> {
            ClusterJobGuard guard = ClusterJobGuard.acquire(tx, pl, "company:payroll");
            if (guard == null) return null;
            try (guard) {
            long now = Sql.now(tx);
            long periodKey = Math.floorDiv(now, intervalMinutes * 60_000L);
            for (Company c : Sql.list(tx, tx.dialect().selectForUpdate("SELECT * FROM companies WHERE active=1 ORDER BY id"), CompanyModels::company)) {
                String operationId = "company-payroll:" + intervalMinutes + ":" + periodKey + ":" + c.id();
                String fingerprint = OperationStore.fingerprint("COMPANY_PAYROLL", Long.toString(intervalMinutes), Long.toString(periodKey), c.id());
                if (!OperationStore.begin(tx, operationId, "COMPANY_PAYROLL", fingerprint)) continue;

                List<Member> ms = Sql.list(tx,
                        "SELECT * FROM company_members WHERE company=?",
                        CompanyModels::member, c.id()).stream().filter(m -> m.salary().signum() > 0).toList();
                BigDecimal paid = BigDecimal.ZERO, unpaid = BigDecimal.ZERO;
                for (Member m : ms) {
                    UUID employee = UUID.fromString(m.uuid());
                    if (Ledger.bal(tx, Acct.company(c.id()), c.currency()).compareTo(m.salary()) >= 0) {
                        Ledger.settleOnceResult(tx, Acct.company(c.id()), Acct.player(employee), c.currency(),
                                m.salary(), BigDecimal.ZERO, "INCOME", employee, "SALARY", c.name(),
                                operationId + ":employee:" + employee);
                        book(tx, c.id(), "SALARY", m.salary().negate(), m.name());
                        adjustDistributableProfit(tx, c.id(), m.salary().negate());
                        paid = paid.add(m.salary());
                        Notify.to(tx, employee, "company-salary", Money.fmt(c.currency(), m.salary()), c.name());
                    } else {
                        unpaid = unpaid.add(m.salary());
                        Notify.to(tx, employee, "company-salary-unpaid",
                                Money.fmt(c.currency(), m.salary()), c.name());
                    }
                }
                Sql.exec(tx, "INSERT INTO payroll_log(company,ts,paid,unpaid,employees,operation_id) VALUES(?,?,?,?,?,?)",
                        c.id(), now, paid, unpaid, ms.size(), operationId);
                OperationStore.complete(tx, operationId, paid.toPlainString() + "|" + unpaid.toPlainString());
                if (unpaid.signum() > 0 && !c.ceo().isEmpty()) {
                    UUID ceo = UUID.fromString(c.ceo());
                    tx.afterCommit(() -> {
                        Player cp = Bukkit.getPlayer(ceo);
                        if (cp != null) Msg.send(cp, "company-payroll-short", c.name());
                    });
                }
            }
            return null;
            }
        });
    }

    public CompletableFuture<BigDecimal> dividend(Player p, String id, BigDecimal perShare, boolean admin) {
        return dividend(p, id, perShare, admin, UUID.randomUUID().toString());
    }

    public CompletableFuture<BigDecimal> dividend(Player p, String id, BigDecimal perShare,
                                                   boolean admin, String operationId) {
        if (p == null || id == null || perShare == null || operationId == null
                || operationId.isBlank() || operationId.length() > 64) {
            return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        }
        boolean adminAllowed = authorizedAdmin(p, admin);
        UUID u = p.getUniqueId();
        return pl.db().tx(tx -> {
            String fingerprint = OperationStore.fingerprint("COMPANY_DIVIDEND", u.toString(), id,
                    perShare.stripTrailingZeros().toPlainString(), Boolean.toString(adminAllowed));
            if (!OperationStore.begin(tx, operationId, "COMPANY_DIVIDEND", fingerprint)) {
                String previous = OperationStore.result(tx, operationId);
                if (previous == null) throw new EcoException("operation-incomplete");
                try { return new BigDecimal(previous); }
                catch (NumberFormatException invalid) { throw new EcoException("operation-incomplete"); }
            }
            Company c = load(tx, id);
            need(tx, id, u, "DIVIDENDS", adminAllowed);
            BigDecimal total = dividendTx(tx, c, perShare, operationId);
            OperationStore.complete(tx, operationId, total.toPlainString());
            return total;
        });
    }

    private BigDecimal dividendTx(Tx tx, Company c, BigDecimal perShare, String operationId) throws SQLException {
        perShare = perShare.setScale(8, RoundingMode.DOWN);
        List<String[]> holders = Sql.list(tx,
                "SELECT owner,SUM(shares) FROM ("
                        + "SELECT owner,shares FROM holdings WHERE company=? AND shares>0 "
                        + "UNION ALL "
                        + "SELECT owner,amount-filled AS shares FROM stock_orders "
                        + "WHERE company=? AND side='SELL' AND state='OPEN' AND amount>0 AND filled>=0 AND amount>filled"
                        + ") AS company_holders GROUP BY owner",
                rs -> new String[]{rs.getString(1), rs.getString(2)}, c.id(), c.id());
        BigDecimal total = BigDecimal.ZERO;
        for (String[] h : holders) total = total.add(Money.scale(c.currency(), perShare.multiply(new BigDecimal(h[1]))));
        if (total.signum() <= 0) throw new EcoException("dividend-zero");
        String profitRaw = Sql.one(tx, "SELECT distributable_profit FROM companies WHERE id=?",
                rs -> rs.getString(1), c.id());
        BigDecimal distributableProfit = profitRaw == null ? BigDecimal.ZERO : new BigDecimal(profitRaw);
        if (distributableProfit.compareTo(total) < 0) throw new EcoException("company-insufficient");
        if (Ledger.bal(tx, Acct.company(c.id()), c.currency()).compareTo(total) < 0) throw new EcoException("company-insufficient");
        int n = 0;
        for (String[] h : holders) {
            BigDecimal amt = Money.scale(c.currency(), perShare.multiply(new BigDecimal(h[1])));
            if (amt.signum() <= 0) continue;
            UUID hu = UUID.fromString(h[0]);
            if (operationId == null || operationId.isBlank()) {
                throw new SQLException("Dividend payment requires a durable operation receipt.");
            }
            Ledger.settleOnceResult(tx, Acct.company(c.id()), Acct.player(hu), c.currency(), amt,
                    BigDecimal.ZERO, "INCOME", hu, "DIVIDEND", c.ticker(), operationId + ":holder:" + hu);
            n++;
            Notify.to(tx, hu, "dividend-received", Money.fmt(c.currency(), amt), c.ticker());
        }
        book(tx, c.id(), "DIVIDEND", total.negate(), "dividendo " + perShare.stripTrailingZeros().toPlainString() + "/acción");
        adjustDistributableProfit(tx, c.id(), total.negate());
        Sql.exec(tx, "INSERT INTO dividends(company,ts,per_share,total,holders,operation_id) VALUES(?,?,?,?,?,?)",
                c.id(), Sql.now(tx), perShare, total, n, operationId);
        return total;
    }

    public void autoDividends() {
        long intervalHours = Math.max(1L, Math.min(8_760L,
                pl.getConfig().getLong("companies.dividend-interval-hours", 24L)));
        pl.db().tx(tx -> {
            ClusterJobGuard guard = ClusterJobGuard.acquire(tx, pl, "company:auto-dividends");
            if (guard == null) return null;
            try (guard) {
            long periodKey = Math.floorDiv(Sql.now(tx), intervalHours * 3_600_000L);
            for (Company c : Sql.list(tx, tx.dialect().selectForUpdate("SELECT * FROM companies WHERE active=1 ORDER BY id"), CompanyModels::company)) {
                if (c.autoDivPct().signum() <= 0) continue;
                Long held = Sql.one(tx,
                        "SELECT SUM(shares) FROM ("
                                + "SELECT shares FROM holdings WHERE company=? AND shares>0 "
                                + "UNION ALL "
                                + "SELECT amount-filled AS shares FROM stock_orders "
                                + "WHERE company=? AND side='SELL' AND state='OPEN' AND amount>filled"
                                + ") AS company_shareholders",
                        rs -> rs.getLong(1), c.id(), c.id());
                if (held == null || held <= 0) continue;
                String profitRaw = Sql.one(tx, "SELECT distributable_profit FROM companies WHERE id=?",
                        rs -> rs.getString(1), c.id());
                BigDecimal profit = profitRaw == null ? BigDecimal.ZERO : new BigDecimal(profitRaw);
                if (profit.signum() <= 0) continue;
                BigDecimal pool = Money.pct(profit, c.autoDivPct());
                BigDecimal per = pool.divide(BigDecimal.valueOf(held),
                        pl.currencies().getOrDefault(c.currency()).decimals(), RoundingMode.DOWN);
                if (per.signum() <= 0) continue;

                String operationId = "company-auto-dividend:" + intervalHours + ":" + periodKey + ":" + c.id();
                String fingerprint = OperationStore.fingerprint("COMPANY_AUTO_DIVIDEND",
                        Long.toString(intervalHours), Long.toString(periodKey), c.id());
                Tx.Mark mark = tx.savepoint("autodiv");
                try {
                    if (!OperationStore.begin(tx, operationId, "COMPANY_AUTO_DIVIDEND", fingerprint)) {
                        tx.release(mark);
                        continue;
                    }
                    BigDecimal paid = dividendTx(tx, c, per, operationId);
                    OperationStore.complete(tx, operationId, paid.toPlainString());
                    tx.release(mark);
                } catch (EcoException e) {
                    tx.rollbackTo(mark);
                }
            }
            return null;
            }
        });
    }

    public CompletableFuture<Void> setAutoDiv(Player p, String id, BigDecimal pct, boolean admin) {
        if (p == null) return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        boolean adminAllowed = authorizedAdmin(p, admin);
        UUID u = p.getUniqueId();
        return pl.db().tx(tx -> {
            load(tx, id);
            need(tx, id, u, "DIVIDENDS", adminAllowed);
            if (pct.signum() < 0 || pct.compareTo(BigDecimal.valueOf(100)) > 0) throw new EcoException("invalid-amount");
            Sql.exec(tx, "UPDATE companies SET auto_div_pct=? WHERE id=?", pct, id);
            return null;
        });
    }

    public CompletableFuture<Void> setProductPrice(Player p, long productId, BigDecimal price, boolean admin) {
        if (p == null || price == null) return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        boolean adminAllowed = authorizedAdmin(p, admin);
        UUID u = p.getUniqueId();
        return pl.db().tx(tx -> {
            Product pr = Sql.one(tx, "SELECT * FROM company_products WHERE id=?", CompanyModels::product, productId);
            if (pr == null || !pr.active()) throw new EcoException("product-gone");
            Company c = load(tx, pr.company());
            need(tx, pr.company(), u, "PRODUCTS", adminAllowed);
            BigDecimal scaledPrice = Money.scale(c.currency(), price);
            if (scaledPrice.signum() <= 0) throw new EcoException("invalid-amount");
            Sql.exec(tx, "UPDATE company_products SET price=? WHERE id=? AND active=1", scaledPrice, productId);
            return null;
        });
    }

    public CompletableFuture<Void> removeProduct(Player p, long productId, boolean admin) {
        if (p == null) return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        boolean adminAllowed = authorizedAdmin(p, admin);
        UUID u = p.getUniqueId();
        return pl.db().tx(tx -> {
            Product pr = Sql.one(tx, "SELECT * FROM company_products WHERE id=?", CompanyModels::product, productId);
            if (pr == null || !pr.active()) throw new EcoException("product-gone");
            Company company = load(tx, pr.company());
            need(tx, pr.company(), u, "PRODUCTS", adminAllowed);
            UUID stockRecipient = company.ceo().isEmpty() ? u : UUID.fromString(company.ceo());
            if ("PRODUCT".equals(pr.kind()) && (pr.stock() < 0 || (pr.stockCostKnown()
                    ? pr.stockCost().signum() < 0 : pr.stockCost().signum() != 0))) {
                throw new EcoException("invalid-amount");
            }
            if (pr.kind().equals("PRODUCT") && pr.stock() > 0) {
                // Company inventory belongs to the company, not whichever director removes the listing.
                Mailbox.add(tx, stockRecipient, Inv.decodeOr(pr.itemData(), pr.material()), pr.stock(), "company-return");
            }
            BigDecimal removedCost = pr.stockCostKnown() ? pr.stockCost() : BigDecimal.ZERO;
            // A cost-only residual with zero units is a valuation correction, not a stock movement.
            // Keep the inventory ledger quantity strictly positive as enforced by the database trigger.
            if (pr.stock() > 0) {
                inventoryBook(tx, pr.company(), productId, "TRANSFER_OUT",
                        pr.stock(), removedCost.negate(), null);
            }
            if (removedCost.signum() > 0) {
                // Returning inventory removes its known asset basis; do not leave it eligible for dividends.
                adjustDistributableProfit(tx, pr.company(), removedCost.negate());
            }
            int removed = Sql.exec(tx,
                    "UPDATE company_products SET active=0,stock=0,stock_cost='0',stock_cost_known=1 WHERE id=? AND active=1",
                    productId);
            if (removed != 1) throw new EcoException("product-gone");
            return null;
        });
    }

    /** Admin: creates a server-owned (default) company with initial capital from the system account. */
    /** Admin: creates a server-owned company. The same ticker request returns the original company. */
    public CompletableFuture<String> adminCreate(Player p, String name, String ticker, String industry,
                                                  int shares, BigDecimal price, BigDecimal capital) {
        if (p == null || ticker == null) return CompletableFuture.failedFuture(new EcoException("company-bad-ticker"));
        String canonical = ticker.trim().toUpperCase(java.util.Locale.ROOT);
        String operationId = "company-admin-create:" + p.getUniqueId() + ":" + canonical.toLowerCase(java.util.Locale.ROOT);
        return adminCreate(p, name, canonical, industry, shares, price, capital, operationId);
    }

    public CompletableFuture<String> adminCreate(Player p, String name, String ticker, String industry,
                                                  int shares, BigDecimal price, BigDecimal capital, String operationId) {
        if (p == null || name == null || ticker == null || industry == null || price == null || capital == null
                || operationId == null || operationId.isBlank() || operationId.length() > 120) {
            return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        }
        if (!p.hasPermission("sourceeconomy.company.admin")) {
            return CompletableFuture.failedFuture(new EcoException("no-permission"));
        }
        String actor = p.getName();
        String t = ticker.trim().toUpperCase(java.util.Locale.ROOT);
        String cleanName = name.trim();
        if (!t.matches("[A-Z]{2,5}")) return CompletableFuture.failedFuture(new EcoException("company-bad-ticker"));
        if (cleanName.length() < 3 || cleanName.length() > 32) {
            return CompletableFuture.failedFuture(new EcoException("company-bad-name"));
        }
        return pl.db().tx(tx -> {
            String fingerprint = OperationStore.fingerprint("COMPANY_ADMIN_CREATE", p.getUniqueId().toString(),
                    cleanName, t, industry, Integer.toString(shares), price.stripTrailingZeros().toPlainString(),
                    capital.stripTrailingZeros().toPlainString());
            if (!OperationStore.begin(tx, operationId, "COMPANY_ADMIN_CREATE", fingerprint)) {
                String previous = OperationStore.result(tx, operationId);
                if (previous == null || previous.isBlank()) throw new EcoException("operation-incomplete");
                return previous;
            }
            if (shares <= 0 || price.signum() <= 0 || capital.signum() < 0) throw new EcoException("invalid-amount");
            if (Sql.count(tx, "SELECT COUNT(*) FROM companies WHERE ticker=? OR " + tx.dialect().lower("name") + "=" + tx.dialect().lower("?"), t, cleanName) > 0) {
                throw new EcoException("company-exists");
            }
            String cur = pl.currencies().defId();
            BigDecimal scaledPrice = Money.scale(cur, price);
            BigDecimal scaledCapital = Money.scale(cur, capital);
            if (scaledPrice.signum() <= 0 || capital.signum() > 0 && scaledCapital.signum() <= 0) {
                throw new EcoException("invalid-amount");
            }
            String cid = t.toLowerCase(java.util.Locale.ROOT);
            Sql.exec(tx, "INSERT INTO companies(id,name,ticker,industry,description,kind,ceo,currency,total_shares,price,prev_price,listed,ipo_remaining,ipo_price,created,icon) VALUES(?,?,?,?,?,'DEFAULT','',?,?,?,?,1,?,?,?,?)",
                    cid, cleanName, t, industry, "", cur, shares, scaledPrice, scaledPrice, shares, scaledPrice, Sql.now(tx), "GOLD_BLOCK");
            if (scaledCapital.signum() > 0) {
                Ledger.transferLinked(tx, Acct.SYSTEM, Acct.company(cid), cur, scaledCapital, "COMPANY_CAPITAL", cid, operationId);
                book(tx, cid, "CAPITAL", scaledCapital, "capital inicial");
            }
            Audit.log(tx, actor, "company.admin-create", cid, cleanName);
            OperationStore.complete(tx, operationId, cid);
            tx.afterCommit(() -> cacheCurrency(cid, cur));
            ClusterEvents.publish(tx, pl, "COMPANY_CACHE_RELOAD", "");
            return cid;
        });
    }

    /** Admin: assign the CEO of any company (the previous CEO becomes director). */
    public CompletableFuture<Void> setCeo(Player p, String id, String targetName) {
        if (p == null || !p.hasPermission("sourceeconomy.company.admin")) {
            return CompletableFuture.failedFuture(new EcoException("no-permission"));
        }
        String actor = p.getName();
        return pl.db().tx(tx -> {
            Company c = load(tx, id);
            Players.Ref r = Players.require(tx, targetName);
            String nu = r.uuid().toString();
            if (!c.ceo().isEmpty() && !c.ceo().equals(nu)) Sql.exec(tx, "UPDATE company_members SET role='DIRECTOR', flags=? WHERE company=? AND uuid=?", CompanyModels.defaultFlags("DIRECTOR"), id, c.ceo());
            if (Sql.count(tx, "SELECT COUNT(*) FROM company_members WHERE company=? AND uuid=?", id, nu) == 0)
                Sql.exec(tx, "INSERT INTO company_members(company,uuid,name,role,flags,hired) VALUES(?,?,?,'CEO',?,?)", id, nu, r.name(), CompanyModels.defaultFlags("CEO"), Sql.now(tx));
            else Sql.exec(tx, "UPDATE company_members SET role='CEO', flags=? WHERE company=? AND uuid=?", CompanyModels.defaultFlags("CEO"), id, nu);
            Sql.exec(tx, "UPDATE companies SET ceo=? WHERE id=?", nu, id);
            Audit.log(tx, actor, "company.set-ceo", id, r.name());
            return null;
        });
    }
}
