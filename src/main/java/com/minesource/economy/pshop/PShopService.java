package com.minesource.economy.pshop;

import com.minesource.economy.core.Acct;
import com.minesource.economy.core.Audit;
import com.minesource.economy.core.EcoException;
import com.minesource.economy.core.SourceEconomyPlugin;
import com.minesource.economy.core.Inv;
import com.minesource.economy.core.ItemOperation;
import com.minesource.economy.core.Ledger;
import com.minesource.economy.core.Mailbox;
import com.minesource.economy.core.Money;
import com.minesource.economy.core.OperationStore;
import com.minesource.economy.core.Msg;
import com.minesource.economy.core.Players;
import com.minesource.economy.core.Sql;
import com.minesource.economy.core.Tx;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

public final class PShopService {
    private final SourceEconomyPlugin pl;

    public PShopService(SourceEconomyPlugin pl) { this.pl = pl; }

    public record Shop(long id, String owner, String ownerName, String name, String description, String icon, boolean open, String currency, long created, int items) {}
    public record Item(long id, long shopId, String itemData, String material, String itemName, BigDecimal price, int stock, int sold) {}

    static final String SHOP_SQL = "SELECT s.*, (SELECT COUNT(*) FROM pshop_items i WHERE i.shop_id=s.id AND i.stock>0) AS cnt FROM pshops s";

    static Shop shop(ResultSet rs) throws SQLException {
        return new Shop(rs.getLong("id"), rs.getString("owner"), rs.getString("owner_name"), rs.getString("name"), rs.getString("description"), rs.getString("icon"),
                rs.getInt("open") == 1, rs.getString("currency"), rs.getLong("created"), rs.getInt("cnt"));
    }

    static Item item(ResultSet rs) throws SQLException {
        return new Item(rs.getLong("id"), rs.getLong("shop_id"), rs.getString("item_data"), rs.getString("material"), rs.getString("item_name"), Sql.decOr0(rs, "price"), rs.getInt("stock"), rs.getInt("sold"));
    }

    public CompletableFuture<List<Shop>> openShops() {
        return pl.db().read(tx -> Sql.list(tx, SHOP_SQL + " WHERE s.open=1 ORDER BY cnt DESC, s.name", PShopService::shop));
    }

    public CompletableFuture<List<Shop>> mine(UUID id) {
        return pl.db().read(tx -> Sql.list(tx, SHOP_SQL + " WHERE s.owner=? OR s.id IN (SELECT shop_id FROM pshop_managers WHERE uuid=?) ORDER BY s.name", PShopService::shop, id.toString(), id.toString()));
    }

    public CompletableFuture<Shop> get(long id) {
        return pl.db().read(tx -> Sql.one(tx, SHOP_SQL + " WHERE s.id=?", PShopService::shop, id));
    }

    public CompletableFuture<List<Item>> items(long shopId, boolean all) {
        return pl.db().read(tx -> Sql.list(tx, "SELECT * FROM pshop_items WHERE shop_id=?" + (all ? "" : " AND stock>0") + " ORDER BY material", PShopService::item, shopId));
    }

    public CompletableFuture<Item> itemById(long id) {
        return pl.db().read(tx -> Sql.one(tx, "SELECT * FROM pshop_items WHERE id=?", PShopService::item, id));
    }

    public CompletableFuture<List<String[]>> managers(long shopId) {
        return pl.db().read(tx -> Sql.list(tx, "SELECT uuid,name FROM pshop_managers WHERE shop_id=?", rs -> new String[]{rs.getString(1), rs.getString(2)}, shopId));
    }

    public int maxShops(Player p) {
        int best = pl.getConfig().getInt("playershops.max-shops", 3);
        for (var pe : p.getEffectivePermissions()) {
            String n = pe.getPermission();
            if (pe.getValue() && n.startsWith("sourceeconomy.pshop.limit.")) {
                try { best = Math.max(best, Integer.parseInt(n.substring("sourceeconomy.pshop.limit.".length()))); } catch (NumberFormatException ignored) {}
            }
        }
        return best;
    }

    /** Resolves the parent first, then locks shop -> item to keep a stable lock order. */
    private Item loadItemForUpdate(Tx tx, long itemId) throws SQLException {
        Long shopId = Sql.one(tx, "SELECT shop_id FROM pshop_items WHERE id=?", rs -> rs.getLong(1), itemId);
        if (shopId == null) throw new EcoException("pshop-gone");
        load(tx, shopId);
        Item item = Sql.one(tx, tx.dialect().selectForUpdate(
                        "SELECT * FROM pshop_items WHERE id=? AND shop_id=?"),
                PShopService::item, itemId, shopId);
        if (item == null) throw new EcoException("pshop-gone");
        return item;
    }

    private boolean canManage(Tx tx, Shop s, UUID u) throws SQLException {
        return s.owner().equals(u.toString()) || Sql.count(tx, "SELECT COUNT(*) FROM pshop_managers WHERE shop_id=? AND uuid=?", s.id(), u.toString()) > 0;
    }

    private Shop load(Tx tx, long id) throws SQLException {
        Shop s = Sql.one(tx, tx.dialect().selectForUpdate(SHOP_SQL + " WHERE s.id=?"), PShopService::shop, id);
        if (s == null) throw new EcoException("pshop-gone");
        return s;
    }

    public CompletableFuture<Long> create(Player p, String name) {
        return create(p, name, UUID.randomUUID().toString());
    }

    public CompletableFuture<Long> create(Player p, String name, String operationId) {
        if (p == null || name == null || name.isBlank() || name.length() > 64
                || operationId == null || operationId.isBlank() || operationId.length() > 80) {
            return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        }
        UUID id = p.getUniqueId();
        String owner = p.getName();
        int max = maxShops(p);
        BigDecimal cost = Money.dec(pl.getConfig().getString("playershops.creation-cost", "0"), BigDecimal.ZERO);
        return pl.db().tx(tx -> {
            String cur = pl.currencies().defId();
            String fingerprint = OperationStore.fingerprint("PSHOP_CREATE", id.toString(), name.trim());
            if (!OperationStore.begin(tx, operationId, "PSHOP_CREATE", fingerprint)) {
                String previous = OperationStore.result(tx, operationId);
                if (previous == null) throw new EcoException("operation-incomplete");
                try { return Long.parseLong(previous); }
                catch (NumberFormatException invalid) { throw new EcoException("operation-incomplete"); }
            }
            if (Sql.count(tx, "SELECT COUNT(*) FROM pshops WHERE owner=?", id.toString()) >= max) {
                throw new EcoException("pshop-limit", max);
            }
            if (cost.signum() < 0) throw new EcoException("invalid-amount");
            if (cost.signum() > 0) {
                Ledger.transferLinked(tx, Acct.player(id), Acct.TREASURY, cur, cost, "PSHOP_CREATE", name, operationId);
            }
            long shopId = Sql.insert(tx, "INSERT INTO pshops(owner,owner_name,name,description,icon,open,currency,created) VALUES(?,?,?,?,?,1,?,?)",
                    id, owner, name, "", "CHEST", cur, Sql.now(tx));
            OperationStore.complete(tx, operationId, Long.toString(shopId));
            return shopId;
        });
    }

    public CompletableFuture<Void> delete(Player p, long shopId, boolean admin) {
        UUID id = p.getUniqueId();
        String actor = p.getName();
        return pl.db().tx(tx -> {
            Shop s = load(tx, shopId);
            if (!s.owner().equals(id.toString()) && !admin) throw new EcoException("no-permission");
            for (Item i : Sql.list(tx, "SELECT * FROM pshop_items WHERE shop_id=?", PShopService::item, shopId)) {
                if (i.stock() > 0) Mailbox.add(tx, UUID.fromString(s.owner()), Inv.decodeOr(i.itemData(), i.material()), i.stock(), "pshop-closed");
            }
            Sql.exec(tx, "DELETE FROM pshop_items WHERE shop_id=?", shopId);
            Sql.exec(tx, "DELETE FROM pshop_managers WHERE shop_id=?", shopId);
            Sql.exec(tx, "DELETE FROM pshops WHERE id=?", shopId);
            if (!s.owner().equals(id.toString())) Audit.log(tx, actor, "pshop.delete", s.name(), s.ownerName());
            return null;
        });
    }

    /** Reserves the owner's items with a durable journal before adding stock to the shop. */
    public CompletableFuture<Void> addStock(Player p, long shopId, ItemStack tmpl, int qty, BigDecimal price) {
        UUID id = p.getUniqueId();
        if (qty <= 0 || qty > 100_000 || price == null || price.signum() <= 0) {
            return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        }
        final ItemOperation operation;
        try {
            operation = Mailbox.prepareRemoval(p, tmpl, qty, "pshop-stock");
        } catch (RuntimeException | LinkageError error) {
            return CompletableFuture.failedFuture(error);
        }
        ItemStack normalized = tmpl.clone();
        normalized.setAmount(1);
        int maxItems = Math.max(1, Math.min(500, pl.getConfig().getInt("playershops.max-items", 45)));
        CompletableFuture<Void> f = pl.db().tx(tx -> {
            Shop s = load(tx, shopId);
            if (!canManage(tx, s, id)) throw new EcoException("no-permission");
            String operationId = operation.operationId();
            String fingerprint = OperationStore.fingerprint("PSHOP_STOCK", id.toString(), Long.toString(shopId),
                    operation.itemData(), Integer.toString(qty), Money.scale(s.currency(), price).toPlainString());
            if (!OperationStore.begin(tx, operationId, "PSHOP_STOCK", fingerprint)) return null;
            Long existing = Sql.one(tx, tx.dialect().selectForUpdate("SELECT id FROM pshop_items WHERE shop_id=? AND item_data=? AND price=?"), rs -> rs.getLong(1), shopId, operation.itemData(), Money.scale(s.currency(), price));
            if (existing != null) Sql.exec(tx, "UPDATE pshop_items SET stock=stock+? WHERE id=?", qty, existing);
            else {
                if (Sql.count(tx, "SELECT COUNT(*) FROM pshop_items WHERE shop_id=?", shopId) >= maxItems) throw new EcoException("pshop-full");
                Sql.exec(tx, "INSERT INTO pshop_items(shop_id,item_data,material,item_name,price,stock) VALUES(?,?,?,?,?,?)",
                        shopId, operation.itemData(), normalized.getType().name(), Inv.name(normalized), Money.scale(s.currency(), price), qty);
            }
            Mailbox.commitItemOperation(tx, operation);
            OperationStore.complete(tx, operationId, "stock-added");
            return null;
        });
        f.whenComplete((r, t) -> { if (t != null) Mailbox.refundItemOperation(operation); });
        return f;
    }

    public CompletableFuture<Void> withdrawStock(Player p, long itemId, int qty, boolean removeEntry) {
        return withdrawStock(p, itemId, qty, removeEntry, UUID.randomUUID().toString());
    }

    public CompletableFuture<Void> withdrawStock(Player p, long itemId, int qty, boolean removeEntry, String operationId) {
        UUID id = p.getUniqueId();
        if (operationId == null || operationId.isBlank() || operationId.length() > 96) {
            return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        }
        return pl.db().tx(tx -> {
            String fingerprint = OperationStore.fingerprint("PSHOP_WITHDRAW", id.toString(),
                    Long.toString(itemId), Integer.toString(qty), Boolean.toString(removeEntry));
            if (!OperationStore.begin(tx, operationId, "PSHOP_WITHDRAW", fingerprint)) return null;
            Item i = loadItemForUpdate(tx, itemId);
            if (i == null) throw new EcoException("pshop-gone");
            Shop s = load(tx, i.shopId());
            if (!canManage(tx, s, id)) throw new EcoException("no-permission");
            int q = removeEntry ? i.stock() : qty;
            if (q < 0 || q > i.stock()) throw new EcoException("out-of-stock");
            if (q > 0) Mailbox.add(tx, id, Inv.decodeOr(i.itemData(), i.material()), q,
                    "pshop-withdraw", operationId + ":item");
            if (removeEntry) Sql.exec(tx, "DELETE FROM pshop_items WHERE id=?", itemId);
            else Sql.exec(tx, "UPDATE pshop_items SET stock=stock-? WHERE id=?", q, itemId);
            OperationStore.complete(tx, operationId, "stock-withdrawn");
            return null;
        });
    }

    public CompletableFuture<Void> setPrice(Player p, long itemId, BigDecimal price) {
        UUID id = p.getUniqueId();
        return pl.db().tx(tx -> {
            Item i = loadItemForUpdate(tx, itemId);
            if (i == null) throw new EcoException("pshop-gone");
            Shop s = load(tx, i.shopId());
            if (!canManage(tx, s, id)) throw new EcoException("no-permission");
            if (price.signum() <= 0) throw new EcoException("invalid-amount");
            Sql.exec(tx, "UPDATE pshop_items SET price=? WHERE id=?", Money.scale(s.currency(), price), itemId);
            return null;
        });
    }

    public record BuyResult(BigDecimal total, String currency, String itemName) {}

    public CompletableFuture<BuyResult> buy(Player p, long itemId, int qty) {
        return buy(p, itemId, qty, UUID.randomUUID().toString());
    }

    public CompletableFuture<BuyResult> buy(Player p, long itemId, int qty, String operationId) {
        UUID id = p.getUniqueId();
        String name = p.getName();
        if (operationId == null || operationId.isBlank() || operationId.length() > 96) {
            return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        }
        BigDecimal commissionPercent = Money.dec(pl.getConfig().getString("playershops.commission-percent", "2"), BigDecimal.ZERO);
        return pl.db().tx(tx -> {
            String fingerprint = OperationStore.fingerprint("PSHOP_BUY", id.toString(),
                    Long.toString(itemId), Integer.toString(qty));
            if (!OperationStore.begin(tx, operationId, "PSHOP_BUY", fingerprint)) {
                String stored = OperationStore.result(tx, operationId);
                if (stored == null) throw new EcoException("operation-incomplete");
                String[] fields = stored.split("\\|", 3);
                if (fields.length != 3) throw new EcoException("operation-incomplete");
                try {
                    String itemName = new String(java.util.Base64.getUrlDecoder().decode(fields[2]),
                            java.nio.charset.StandardCharsets.UTF_8);
                    return new BuyResult(new BigDecimal(fields[0]), fields[1], itemName);
                } catch (RuntimeException invalid) {
                    throw new EcoException("operation-incomplete");
                }
            }
            if (qty <= 0 || qty > 100_000) throw new EcoException("invalid-amount");
            Item i = loadItemForUpdate(tx, itemId);
            if (i == null) throw new EcoException("pshop-gone");
            Shop s = load(tx, i.shopId());
            if (!s.open()) throw new EcoException("pshop-closed");
            UUID owner = UUID.fromString(s.owner());
            if (owner.equals(id)) throw new EcoException("pshop-own");
            if (i.stock() < qty) throw new EcoException("out-of-stock");
            BigDecimal total = Money.scale(s.currency(), i.price().multiply(BigDecimal.valueOf(qty)));
            BigDecimal comm = commissionPercent;
            Ledger.Settlement settlement = Ledger.settleOnceResult(tx, Acct.player(id), Acct.player(owner),
                    s.currency(), total, comm, "INCOME", owner, "PSHOP_SALE",
                    s.name() + ": " + i.itemName() + " x" + qty, operationId + ":payment");
            Sql.exec(tx, "UPDATE pshop_items SET stock=stock-?, sold=sold+? WHERE id=?", qty, qty, itemId);
            Mailbox.add(tx, id, Inv.decodeOr(i.itemData(), i.material()), qty, "pshop:" + s.name(), operationId + ":item");
            tx.afterCommit(() -> {
                Player op = Bukkit.getPlayer(owner);
                if (op != null) Msg.send(op, "pshop-sale", qty, i.itemName(), Money.fmt(s.currency(), settlement.net()), name);
            });
            BuyResult result = new BuyResult(total, s.currency(), i.itemName());
            String encodedName = java.util.Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(i.itemName().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            OperationStore.complete(tx, operationId, total.toPlainString() + "|" + s.currency() + "|" + encodedName);
            return result;
        });
    }

    public CompletableFuture<Void> addManager(Player p, long shopId, String name) {
        UUID id = p.getUniqueId();
        return pl.db().tx(tx -> {
            Shop s = load(tx, shopId);
            if (!s.owner().equals(id.toString())) throw new EcoException("no-permission");
            Players.Ref r = Players.require(tx, name);
            Sql.execUpsert(tx, "INSERT INTO pshop_managers(shop_id,uuid,name) VALUES(?,?,?)", "shop_id,uuid", new String[]{"name"}, shopId, r.uuid(), r.name());
            return null;
        });
    }
}
