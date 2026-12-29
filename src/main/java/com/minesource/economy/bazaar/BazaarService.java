package com.minesource.economy.bazaar;

import com.minesource.economy.core.Acct;
import com.minesource.economy.core.ClusterEvents;
import com.minesource.economy.core.ClusterNodeStore;
import com.minesource.economy.core.Audit;
import com.minesource.economy.core.EcoException;
import com.minesource.economy.core.SourceEconomyPlugin;
import com.minesource.economy.core.Inv;
import com.minesource.economy.core.ItemOperation;
import com.minesource.economy.core.Mailbox;
import com.minesource.economy.core.Money;
import com.minesource.economy.core.OperationStore;
import com.minesource.economy.core.Notify;
import com.minesource.economy.core.Msg;
import com.minesource.economy.core.OrderBook;
import com.minesource.economy.core.OrderBook.Level;
import com.minesource.economy.core.OrderBook.Order;
import com.minesource.economy.core.OrderBook.PlaceResult;
import com.minesource.economy.core.Sql;
import com.minesource.economy.core.Tx;
import java.math.BigDecimal;
import java.sql.SQLException;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

public final class BazaarService {
    private final SourceEconomyPlugin pl;
    private final Object cacheLock = new Object();
    private final Map<String, String> currencyOf = new ConcurrentHashMap<>();
    private final Map<String, ItemStack> itemTemplates = new ConcurrentHashMap<>();
    private final OrderBook book;

    public record Product(String id, String name, String material, String category, String currency, boolean active, String itemData) {}
    public record Info(Product product, BigDecimal bestAsk, BigDecimal bestBid, BigDecimal last) {}
    public record Book(List<Level> asks, List<Level> bids, BigDecimal last) {}

    public BazaarService(SourceEconomyPlugin pl) {
        this.pl = pl;
        BigDecimal commissionPercent = Money.dec(pl.getConfig().getString("bazaar.commission-percent", "1.25"), BigDecimal.ZERO)
                .max(BigDecimal.ZERO).min(BigDecimal.valueOf(100));
        int maxOrders = Math.max(1, Math.min(1000, pl.getConfig().getInt("bazaar.max-orders", 28)));
        this.book = new OrderBook("bazaar_orders", Acct.escrow("BAZAAR"), new OrderBook.Assets() {
            @Override public void reserveSeller(Tx tx, UUID owner, String product, int qty) {}

            @Override public void deliver(Tx tx, UUID buyer, String product, int qty, BigDecimal price) throws SQLException {
                Mailbox.add(tx, buyer, template(product), qty, "bazaar");
            }

            @Override public void refund(Tx tx, UUID owner, String product, int qty) throws SQLException {
                Mailbox.add(tx, owner, template(product), qty, "bazaar-return");
            }

            @Override public void refund(Tx tx, UUID owner, String product, int qty, String operationId) throws SQLException {
                Mailbox.add(tx, owner, template(product), qty, "bazaar-return", operationId);
            }

            @Override public void onFill(Tx tx, String product, UUID buyer, UUID seller, BigDecimal price, int qty) throws SQLException {
                Sql.exec(tx, "INSERT INTO bazaar_trades(ts,product,buyer,seller,price,qty) VALUES(?,?,?,?,?,?)", Sql.now(tx), product, buyer, seller, price, qty);
                String cur = cur(product);
                Notify.to(tx, buyer, "bazaar-fill-buy", qty, Inv.name(template(product)), Money.fmt(cur, price));
                Notify.to(tx, seller, "bazaar-fill-sell", qty, Inv.name(template(product)), Money.fmt(cur, price));
            }
        }, this::cur, () -> commissionPercent, () -> maxOrders, "BAZAAR");
    }

    private static Material mat(String product) {
        Material m = Material.matchMaterial(product);
        return m == null ? Material.BARRIER : m;
    }

    private String cur(String product) {
        synchronized (cacheLock) {
            String c = currencyOf.get(product);
            return c == null ? pl.currencies().defId() : c;
        }
    }

    public void loadCache() throws Exception {
        reloadCache().get();
    }

    /** Rebuilds both local product caches from one database snapshot. */
    public CompletableFuture<Void> reloadCache() {
        return products().thenAccept(rows -> {
            Map<String, String> currencies = new java.util.HashMap<>();
            Map<String, ItemStack> templates = new java.util.HashMap<>();
            for (Product p : rows) {
                currencies.put(p.id(), p.currency());
                templates.put(p.id(), Inv.decodeOr(p.itemData(), p.material()));
            }
            synchronized (cacheLock) {
                currencyOf.clear();
                currencyOf.putAll(currencies);
                itemTemplates.clear();
                itemTemplates.putAll(templates);
            }
        });
    }

    private void cacheProduct(String id, String currency, ItemStack template) {
        synchronized (cacheLock) {
            currencyOf.put(id, currency);
            if (template != null) itemTemplates.put(id, template.clone());
        }
    }

    private void removeCachedProduct(String id) {
        synchronized (cacheLock) {
            currencyOf.remove(id);
            itemTemplates.remove(id);
        }
    }

    /** Returns a detached template retaining all custom item metadata. */
    public ItemStack template(String product) {
        synchronized (cacheLock) {
            ItemStack cached = itemTemplates.get(product);
            if (cached != null) return cached.clone();
        }
        if (product != null && product.startsWith("ITEM_")) throw new EcoException("item-data-corrupt");
        return new ItemStack(mat(product));
    }

    public OrderBook book() { return book; }

    public CompletableFuture<List<Product>> products() {
        return pl.db().read(tx -> Sql.list(tx, "SELECT * FROM bazaar_products WHERE active=1 ORDER BY name",
                rs -> new Product(rs.getString("id"), rs.getString("name"), rs.getString("material"), rs.getString("category"), rs.getString("currency"), rs.getInt("active") == 1, rs.getString("item_data"))));
    }

    /**
     * Loads market summaries in bounded batches instead of issuing three queries per product.
     * This keeps GUI refresh query count proportional to batch count, not catalog size.
     */
    public CompletableFuture<List<Info>> infos() {
        return pl.db().read(tx -> {
            List<Product> products = Sql.list(tx, "SELECT * FROM bazaar_products WHERE active=1 ORDER BY name",
                    rs -> new Product(rs.getString("id"), rs.getString("name"), rs.getString("material"), rs.getString("category"), rs.getString("currency"), true, rs.getString("item_data")));
            if (products.isEmpty()) return List.of();

            Map<String, BigDecimal> asks = new java.util.HashMap<>();
            Map<String, BigDecimal> bids = new java.util.HashMap<>();
            Map<String, BigDecimal> lastPrices = new java.util.HashMap<>();
            final int batchSize = 400; // safely below SQLite's historical 999 bind-parameter limit
            for (int offset = 0; offset < products.size(); offset += batchSize) {
                List<Product> batch = products.subList(offset, Math.min(products.size(), offset + batchSize));
                List<String> ids = batch.stream().map(Product::id).toList();
                String placeholders = String.join(",", java.util.Collections.nCopies(ids.size(), "?"));
                Object[] args = ids.toArray();

                String levelsSql = "SELECT product,price FROM bazaar_orders WHERE state='OPEN' AND side=? AND product IN ("
                        + placeholders + ") GROUP BY product,price";
                List<String[]> sellLevels = Sql.list(tx, levelsSql,
                        rs -> new String[]{rs.getString("product"), rs.getString("price")}, prepend("SELL", args));
                for (String[] row : sellLevels) {
                    BigDecimal price = new BigDecimal(row[1]);
                    asks.merge(row[0], price, (left, right) -> left.compareTo(right) <= 0 ? left : right);
                }
                List<String[]> buyLevels = Sql.list(tx, levelsSql,
                        rs -> new String[]{rs.getString("product"), rs.getString("price")}, prepend("BUY", args));
                for (String[] row : buyLevels) {
                    BigDecimal price = new BigDecimal(row[1]);
                    bids.merge(row[0], price, (left, right) -> left.compareTo(right) >= 0 ? left : right);
                }

                String latestSql = "SELECT t.product,t.price FROM bazaar_trades t JOIN "
                        + "(SELECT product,MAX(id) AS latest_id FROM bazaar_trades WHERE product IN ("
                        + placeholders + ") GROUP BY product) latest ON latest.latest_id=t.id";
                for (String[] row : Sql.list(tx, latestSql,
                        rs -> new String[]{rs.getString("product"), rs.getString("price")}, args)) {
                    lastPrices.put(row[0], new BigDecimal(row[1]));
                }
            }

            List<Info> out = new ArrayList<>(products.size());
            for (Product product : products) {
                out.add(new Info(product, asks.get(product.id()), bids.get(product.id()), lastPrices.get(product.id())));
            }
            return out;
        });
    }

    private static Object[] prepend(Object first, Object[] rest) {
        Object[] values = new Object[rest.length + 1];
        values[0] = first;
        System.arraycopy(rest, 0, values, 1, rest.length);
        return values;
    }

    private BigDecimal last(Tx tx, String product) throws SQLException {
        return Sql.one(tx, "SELECT price FROM bazaar_trades WHERE product=? ORDER BY id DESC LIMIT 1", rs -> new BigDecimal(rs.getString(1)), product);
    }

    public CompletableFuture<Book> bookOf(String product) {
        return pl.db().read(tx -> new Book(book.levels(tx, product, "SELL", 4), book.levels(tx, product, "BUY", 4), last(tx, product)));
    }

    public CompletableFuture<Void> addProduct(String actor, Material m, String currency) {
        if (m == null || !m.isItem() || currency == null) {
            return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        }
        if (!pl.currencies().exists(currency)) {
            return CompletableFuture.failedFuture(new EcoException("unknown-currency", currency));
        }
        String id = m.name();
        return pl.db().tx(tx -> {
            String existingCurrency = Sql.one(tx, tx.dialect().selectForUpdate("SELECT currency FROM bazaar_products WHERE id=?"), rs -> rs.getString(1), id);
            if (existingCurrency != null) {
                boolean hasOpenOrders = Sql.count(tx,
                        "SELECT COUNT(*) FROM bazaar_orders WHERE product=? AND state='OPEN'", id) > 0;
                if (hasOpenOrders && !currency.equals(existingCurrency)) {
                    throw new EcoException("bazaar-open-orders");
                }
                Sql.exec(tx, "UPDATE bazaar_products SET active=1, currency=? WHERE id=?", currency, id);
            } else {
                Sql.exec(tx, "INSERT INTO bazaar_products(id,name,material,category,currency,active) VALUES(?,?,?,?,?,1)", id, Inv.pretty(m), id, "misc", currency);
            }
            Audit.log(tx, actor, "bazaar.product.add", id, currency);
            ClusterEvents.publish(tx, pl, "BAZAAR_CACHE_RELOAD", "");
            return null;
        }).thenAccept(v -> cacheProduct(id, currency, new ItemStack(m)));
    }

    /** Registers a full item variant (name, lore, enchants, components and other serialised metadata). */
    public CompletableFuture<Void> addProduct(String actor, ItemStack item, String currency) {
        if (item == null || item.getType().isAir() || !item.getType().isItem() || currency == null) {
            return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        }
        if (!pl.currencies().exists(currency)) {
            return CompletableFuture.failedFuture(new EcoException("unknown-currency", currency));
        }
        ItemStack template = item.clone();
        template.setAmount(1);
        final String itemData;
        final String id;
        try {
            itemData = Inv.encode(template);
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(itemData.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            id = "ITEM_" + HexFormat.of().formatHex(digest).substring(0, 40);
        } catch (Exception error) {
            return CompletableFuture.failedFuture(error);
        }
        String name = Inv.name(template);
        String material = template.getType().name();
        return pl.db().tx(tx -> {
            String existingCurrency = Sql.one(tx, tx.dialect().selectForUpdate("SELECT currency FROM bazaar_products WHERE id=?"), rs -> rs.getString(1), id);
            if (existingCurrency != null) {
                boolean hasOpenOrders = Sql.count(tx, "SELECT COUNT(*) FROM bazaar_orders WHERE product=? AND state='OPEN'", id) > 0;
                if (hasOpenOrders && !currency.equals(existingCurrency)) throw new EcoException("bazaar-open-orders");
                Sql.exec(tx, "UPDATE bazaar_products SET active=1,currency=?,name=?,material=?,item_data=? WHERE id=?",
                        currency, name, material, itemData, id);
            } else {
                Sql.exec(tx, "INSERT INTO bazaar_products(id,name,material,category,currency,active,item_data) VALUES(?,?,?,?,?,1,?)",
                        id, name, material, "misc", currency, itemData);
            }
            Audit.log(tx, actor, "bazaar.product.add", id, currency + " " + name);
            ClusterEvents.publish(tx, pl, "BAZAAR_CACHE_RELOAD", "");
            return null;
        }).thenAccept(v -> cacheProduct(id, currency, template));
    }

    public CompletableFuture<Void> removeProduct(String actor, String id) {
        return pl.db().tx(tx -> {
            String existing = Sql.one(tx, tx.dialect().selectForUpdate(
                            "SELECT id FROM bazaar_products WHERE id=?"),
                    rs -> rs.getString(1), id);
            if (existing == null) throw new EcoException("bazaar-no-product");
            if (Sql.count(tx, "SELECT COUNT(*) FROM bazaar_orders WHERE product=? AND state='OPEN'", id) > 0) throw new EcoException("bazaar-open-orders");
            Sql.exec(tx, "UPDATE bazaar_products SET active=0 WHERE id=?", id);
            Audit.log(tx, actor, "bazaar.product.remove", id, "");
            ClusterEvents.publish(tx, pl, "BAZAAR_CACHE_RELOAD", "");
            return null;
        }).thenRun(() -> removeCachedProduct(id));
    }

    private void checkProduct(Tx tx, String product) throws SQLException {
        String currency = Sql.one(tx, tx.dialect().selectForUpdate(
                        "SELECT currency FROM bazaar_products WHERE id=? AND active=1"),
                rs -> rs.getString(1), product);
        if (currency == null) throw new EcoException("bazaar-no-product");
    }

    /** side BUY: limit/market buy; SELL: inventory custody is journaled before the order transaction. */
    public CompletableFuture<PlaceResult> place(Player p, String product, String side, BigDecimal price, int amount) {
        return place(p, product, side, price, amount, null);
    }

    /** Stable request key is used for BUY orders; SELL orders use their inventory-journal key. */
    public CompletableFuture<PlaceResult> place(Player p, String product, String side, BigDecimal price,
                                                 int amount, String requestId) {
        if (p == null || product == null || product.isBlank() || amount <= 0
                || (!"BUY".equals(side) && !"SELL".equals(side))
                || (price != null && price.signum() <= 0)) {
            return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        }
        UUID id = p.getUniqueId();
        String name = p.getName();
        boolean sell = "SELL".equals(side);
        if (!sell && requestId != null && (requestId.isBlank() || requestId.length() > 80)) {
            return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        }
        ItemStack tmpl = template(product);
        final ItemOperation operation;
        if (sell) {
            try {
                operation = Mailbox.prepareRemoval(p, tmpl, amount, "bazaar-sell");
            } catch (RuntimeException | LinkageError error) {
                return CompletableFuture.failedFuture(error);
            }
        } else {
            operation = null;
        }
        final String operationId = operation == null
                ? (requestId == null ? UUID.randomUUID().toString() : requestId)
                : operation.operationId();
        CompletableFuture<PlaceResult> f = pl.db().tx(tx -> {
            String fingerprint = OperationStore.fingerprint("BAZAAR_ORDER", id.toString(), product, side,
                    price == null ? null : price.toPlainString(), Integer.toString(amount), Boolean.toString(price == null));
            if (!OperationStore.begin(tx, operationId, "BAZAAR_ORDER", fingerprint)) {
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
            checkProduct(tx, product);
            PlaceResult result = book.place(tx, id, name, product, side, price, amount, price == null, operationId);
            if (operation != null) Mailbox.commitItemOperation(tx, operation);
            String stored = result.orderId() + "|" + result.filled() + "|" + result.remaining() + "|" + result.money().toPlainString();
            OperationStore.complete(tx, operationId, stored);
            return result;
        });
        if (operation != null) f.whenComplete((r, t) -> { if (t != null) Mailbox.refundItemOperation(operation); });
        return f;
    }

    public CompletableFuture<Void> cancel(Player p, long orderId, boolean admin) {
        return cancel(p, orderId, admin, UUID.randomUUID().toString());
    }

    public CompletableFuture<Void> cancel(Player p, long orderId, boolean admin, String operationId) {
        UUID id = p.getUniqueId();
        if (operationId == null || operationId.isBlank() || operationId.length() > 80) {
            return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        }
        return pl.db().tx(tx -> {
            String fingerprint = OperationStore.fingerprint("BAZAAR_CANCEL", id.toString(),
                    Long.toString(orderId), Boolean.toString(admin));
            if (!OperationStore.begin(tx, operationId, "BAZAAR_CANCEL", fingerprint)) return null;
            book.cancel(tx, orderId, id, admin, operationId);
            OperationStore.complete(tx, operationId, "cancelled");
            return null;
        });
    }

    public CompletableFuture<List<Order>> myOrders(UUID id) {
        return pl.db().read(tx -> book.orders(tx, id));
    }

    public String currencyOf(String product) { return cur(product); }

    /** Seeds a few common products on first run. */
    public void seed() throws Exception {
        pl.db().tx(tx -> {
            ClusterNodeStore.lockBootstrap(tx);
            if (Sql.count(tx, "SELECT COUNT(*) FROM bazaar_products") > 0) return null;
            String cur = pl.currencies().defId();
            for (String n : new String[]{"COBBLESTONE", "COAL", "IRON_INGOT", "GOLD_INGOT", "DIAMOND", "EMERALD", "REDSTONE", "LAPIS_LAZULI", "OAK_LOG", "WHEAT", "CARROT", "POTATO", "BONE", "STRING", "GUNPOWDER", "ENDER_PEARL", "BLAZE_ROD", "COPPER_INGOT", "QUARTZ", "SUGAR_CANE"}) {
                Material m = Material.matchMaterial(n);
                if (m == null) continue;
                Sql.exec(tx, "INSERT INTO bazaar_products(id,name,material,category,currency,active) VALUES(?,?,?,?,?,1)", m.name(), Inv.pretty(m), m.name(), "misc", cur);
            }
            ClusterEvents.publish(tx, pl, "BAZAAR_CACHE_RELOAD", "");
            return null;
        }).get();
    }
}
