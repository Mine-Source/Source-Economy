package com.economycore.core;

import java.sql.SQLException;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

/**
 * Durable pending-item ledger. Modules store owed items in the same SQLite transaction as the corresponding money movement.
 * Delivery to a Bukkit inventory is a separate main-thread operation and cannot be committed atomically with SQLite;
 * the claim/update sequence minimizes normal-operation races but still needs crash-recovery testing.
 */
public final class Mailbox {
    private Mailbox() {}

    public record Row(long id, String itemData, int amount, String source, long ts) {}

    private static final Set<UUID> BUSY = ConcurrentHashMap.newKeySet();

    public static void add(Tx tx, UUID owner, String itemData, int amount, String source) throws SQLException {
        if (amount <= 0) return;
        if (owner == null || itemData == null || itemData.isBlank() || itemData.length() > (1_048_576L * 4L / 3L) + 8L
                || source == null || source.length() > 128) throw new EcoException("invalid-amount");
        Sql.exec(tx, "INSERT INTO pending_items(owner,item_data,amount,source,ts) VALUES(?,?,?,?,?)", owner, itemData, amount, source, System.currentTimeMillis());
        tx.afterCommit(() -> {
            Player p = Bukkit.getPlayer(owner);
            if (p != null) deliver(p);
        });
    }

    public static void add(Tx tx, UUID owner, ItemStack tmpl, int amount, String source) throws SQLException {
        add(tx, owner, Inv.encode(tmpl), amount, source);
    }

    /** Returns removed items durably; queue pressure is retried before any in-memory fallback is attempted. */
    public static void refund(UUID owner, ItemStack tmpl, int amount, String source) {
        if (amount <= 0) return;
        EconomyCore pl = EconomyCore.get();
        final String data;
        final ItemStack fallback;
        try {
            fallback = tmpl.clone();
            data = Inv.encode(fallback);
        } catch (Throwable t) {
            pl.getLogger().severe("Mailbox serialization failed; attempting direct recovery. owner=" + owner + " amount=" + amount + " source=" + source + " error=" + t);
            ItemStack direct = tmpl == null ? null : tmpl.clone();
            Tasks.sync(() -> {
                Player online = Bukkit.getPlayer(owner);
                if (online == null || direct == null) {
                    pl.getLogger().severe("ITEMS NOT REFUNDED (serialization failed and player offline). Manual recovery required. owner="
                            + owner + " amount=" + amount + " source=" + source + " item=" + direct);
                    return;
                }
                int left = Inv.give(online, direct, amount);
                pl.getLogger().severe("Direct inventory recovery after serialization failure. owner=" + owner + " amount=" + amount
                        + " delivered=" + (amount - left) + " left=" + left + " source=" + source);
            });
            return;
        }
        persistRefund(pl, owner, data, fallback, amount, source, 0);
    }

    private static void persistRefund(EconomyCore pl, UUID owner, String data, ItemStack fallback, int amount, String source, int attempt) {
        if (attempt > 5) {
            pl.getLogger().severe("ITEMS NOT REFUNDED after retry limit. Manual recovery required. owner=" + owner + " amount=" + amount + " source=" + source + " itemData=" + data);
            return;
        }
        pl.db().tx(tx -> { add(tx, owner, data, amount, source); return null; }).whenComplete((r, t) -> {
            if (t == null) return;
            if (attempt < 5) {
                java.util.concurrent.CompletableFuture.delayedExecutor(250L, java.util.concurrent.TimeUnit.MILLISECONDS)
                        .execute(() -> persistRefund(pl, owner, data, fallback, amount, source, attempt + 1));
                return;
            }
            if (!pl.isEnabled()) {
                pl.getLogger().severe("ITEMS NOT REFUNDED (database unavailable during shutdown and player inventory cannot be accessed safely). Manual recovery required. owner="
                        + owner + " amount=" + amount + " source=" + source + " itemData=" + data + " error=" + t);
                return;
            }
            Tasks.sync(() -> {
                Player online = Bukkit.getPlayer(owner);
                if (online != null) {
                    int left = Inv.give(online, fallback, amount);
                    pl.getLogger().severe("Mailbox persistence failed after retries; attempted direct inventory recovery. owner="
                            + owner + " amount=" + amount + " delivered=" + (amount - left) + " left=" + left + " source=" + source + " itemData=" + data + " error=" + t);
                } else {
                    pl.getLogger().severe("ITEMS NOT REFUNDED (database unavailable and player offline). Manual recovery required. owner="
                            + owner + " amount=" + amount + " source=" + source + " itemData=" + data + " error=" + t);
                }
            });
        });
    }

    public static List<Row> list(Tx tx, UUID owner, int limit) throws SQLException {
        return Sql.list(tx, "SELECT id,item_data,amount,source,ts FROM pending_items WHERE owner=? ORDER BY id LIMIT ?",
                rs -> new Row(rs.getLong(1), rs.getString(2), rs.getInt(3), rs.getString(4), rs.getLong(5)), owner, limit);
    }

    public static void deliver(Player p) {
        EconomyCore pl = EconomyCore.get();
        UUID id = p.getUniqueId();
        if (!BUSY.add(id)) return;
        pl.db().tx(tx -> list(tx, id, 200)).whenComplete((rows, t) -> Tasks.sync(() -> {
            if (t != null || rows == null || rows.isEmpty()) { BUSY.remove(id); return; }
            step(p, rows, 0, 0);
        }));
    }

    private static void step(Player p, List<Row> rows, int i, int given) {
        UUID id = p.getUniqueId();
        if (i >= rows.size() || !p.isOnline()) { finish(p, given, p.isOnline() && rows.size() >= 200); return; }
        Row r = rows.get(i);
        ItemStack tmpl = Inv.decode(r.itemData());
        if (tmpl == null) {
            // Keep the durable row untouched, but do not let one corrupt row block later valid deliveries.
            EconomyCore.get().getLogger().severe("Mailbox item could not be decoded; row retained for recovery. owner="
                    + id + " row=" + r.id() + " source=" + r.source());
            step(p, rows, i + 1, given);
            return;
        }
        int fit = Inv.space(p, tmpl);
        if (fit <= 0) { finish(p, given); Msg.send(p, "mailbox-full"); return; }
        int take = Math.min(fit, r.amount());
        EconomyCore.get().db().tx(tx -> {
            int n = Sql.exec(tx, "UPDATE pending_items SET amount=amount-? WHERE id=? AND amount>=?", take, r.id(), take);
            if (n == 0) return false;
            Sql.exec(tx, "DELETE FROM pending_items WHERE id=? AND amount<=0", r.id());
            return true;
        }).whenComplete((ok, t) -> Tasks.sync(() -> {
            int g = given;
            if (t == null && Boolean.TRUE.equals(ok)) {
                int before = Inv.count(p, tmpl);
                int left;
                try {
                    left = Inv.give(p, tmpl, take);
                } catch (Throwable deliveryError) {
                    int delivered = 0;
                    try { delivered = Math.max(0, Math.min(take, Inv.count(p, tmpl) - before)); } catch (Throwable ignored) {}
                    left = take - delivered;
                    EconomyCore.get().getLogger().log(java.util.logging.Level.SEVERE,
                            "Mailbox inventory delivery failed; attempting to restore undelivered items. owner=" + id + " row=" + r.id(), deliveryError);
                }
                g += take - left;
                if (left > 0) {
                    final int back = left;
                    EconomyCore.get().db().tx(tx -> { Mailbox.add(tx, id, r.itemData(), back, r.source()); return null; })
                            .whenComplete((restored, restoreError) -> {
                                if (restoreError != null) EconomyCore.get().getLogger().severe("Mailbox partial-delivery restore failed; manual recovery required. owner="
                                        + id + " row=" + r.id() + " amount=" + back + " error=" + restoreError);
                            });
                }
            }
            if (take < r.amount()) { finish(p, g); Msg.send(p, "mailbox-full"); }
            else step(p, rows, i + 1, g);
        }));
    }

    private static void finish(Player p, int given) { finish(p, given, false); }

    private static void finish(Player p, int given, boolean more) {
        BUSY.remove(p.getUniqueId());
        if (given > 0) Msg.send(p, "mailbox-delivered", given);
        if (more && p.isOnline()) Tasks.later(1L, () -> deliver(p));
    }
}
