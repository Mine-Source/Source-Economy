package com.minesource.economy.trader;

import com.minesource.economy.core.Acct;
import com.minesource.economy.core.ClusterEvents;
import com.minesource.economy.core.ClusterJobGuard;
import com.minesource.economy.core.Audit;
import com.minesource.economy.core.EcoException;
import com.minesource.economy.core.SourceEconomyPlugin;
import com.minesource.economy.core.Tasks;
import com.minesource.economy.core.Inv;
import com.minesource.economy.core.ItemOperation;
import com.minesource.economy.core.Ledger;
import com.minesource.economy.core.Mailbox;
import com.minesource.economy.core.Money;
import com.minesource.economy.core.OperationStore;
import com.minesource.economy.core.Sql;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

public final class TraderService {
    private final SourceEconomyPlugin pl;
    /** npc key -> trader id (in-memory copy of trader_bindings for fast event lookups). */
    public volatile Map<String, String> bindings = new ConcurrentHashMap<>();
    private final Set<Long> commandDispatching = ConcurrentHashMap.newKeySet();
    private final String commandWorkerId = UUID.randomUUID().toString();

    public TraderService(SourceEconomyPlugin pl) { this.pl = pl; }

    public record Trader(String id, String name, String permission, boolean enabled, String icon, String ui) {}
    private record CommandDelivery(long id, String operationId, int ordinal, String player, String playerName, String command, int attempts) {}
    public record Offer(long id, String trader, String costItem, int costItemAmt, String costItem2, int costItem2Amt, BigDecimal costMoney, String costCur,
                        String resItem, int resItemAmt, BigDecimal resMoney, String resCur, int maxUses, int globalStock, boolean enabled, int sort,
                        int cooldownSec, String permission, String command) {
        /** True when the vanilla villager window can represent this offer (items for items, nothing else). */
        public boolean nativeOk() {
            if (costItem == null || costItemAmt <= 0 || resItem == null || resItemAmt <= 0) return false;
            if (costMoney != null && costMoney.signum() > 0) return false;
            if (resMoney != null && resMoney.signum() > 0) return false;
            if (command != null && !command.isBlank()) return false;
            return costItemAmt <= 64 && resItemAmt <= 64 && costItem2Amt <= 64;
        }
    }

    static Trader trader(ResultSet rs) throws SQLException {
        String ui = rs.getString("ui");
        return new Trader(rs.getString("id"), rs.getString("name"), rs.getString("permission"), rs.getInt("enabled") == 1, rs.getString("icon"), ui == null ? "AUTO" : ui);
    }

    static Offer offer(ResultSet rs) throws SQLException {
        return new Offer(rs.getLong("id"), rs.getString("trader"), rs.getString("cost_item"), rs.getInt("cost_item_amt"), rs.getString("cost_item2"), rs.getInt("cost_item2_amt"),
                Sql.dec(rs, "cost_money"), rs.getString("cost_currency"), rs.getString("res_item"), rs.getInt("res_item_amt"), Sql.dec(rs, "res_money"), rs.getString("res_currency"),
                rs.getInt("max_uses"), rs.getInt("global_stock"), rs.getInt("enabled") == 1, rs.getInt("sort"), rs.getInt("cooldown_sec"), rs.getString("permission"), rs.getString("command"));
    }

    public void loadBindings() throws Exception {
        reloadBindings().get();
    }

    public CompletableFuture<Void> reloadBindings() {
        return pl.db().read(tx -> Sql.list(tx, "SELECT npc_key, trader FROM trader_bindings",
                        rs -> new String[]{rs.getString(1), rs.getString(2)}))
                .thenAccept(rows -> {
                    Map<String, String> refreshed = new ConcurrentHashMap<>();
                    for (String[] binding : rows) refreshed.put(binding[0], binding[1]);
                    bindings = refreshed;
                });
    }

    public CompletableFuture<List<Trader>> traders() {
        return pl.db().read(tx -> Sql.list(tx, "SELECT * FROM traders ORDER BY name", TraderService::trader));
    }

    public CompletableFuture<Trader> get(String id) {
        return pl.db().read(tx -> Sql.one(tx, "SELECT * FROM traders WHERE id=?", TraderService::trader, id));
    }

    public CompletableFuture<List<Offer>> offers(String trader) {
        return pl.db().read(tx -> Sql.list(tx, "SELECT * FROM trader_offers WHERE trader=? ORDER BY sort, id", TraderService::offer, trader));
    }

    public CompletableFuture<Offer> offer(long id) {
        return pl.db().read(tx -> Sql.one(tx, "SELECT * FROM trader_offers WHERE id=?", TraderService::offer, id));
    }

    public CompletableFuture<Map<Long, Integer>> uses(UUID p, String trader) {
        return pl.db().read(tx -> {
            Map<Long, Integer> m = new ConcurrentHashMap<>();
            for (long[] r : Sql.list(tx, "SELECT u.offer_id,u.uses FROM trader_uses u JOIN trader_offers o ON o.id=u.offer_id WHERE o.trader=? AND u.player=?", rs -> new long[]{rs.getLong(1), rs.getLong(2)}, trader, p.toString())) m.put(r[0], (int) r[1]);
            return m;
        });
    }

    /** offer id -> last use timestamp for this player (for cooldown display). */
    public CompletableFuture<Map<Long, Long>> lastUses(UUID p, String trader) {
        return pl.db().read(tx -> {
            Map<Long, Long> m = new ConcurrentHashMap<>();
            for (long[] r : Sql.list(tx, "SELECT u.offer_id,u.last_use FROM trader_uses u JOIN trader_offers o ON o.id=u.offer_id WHERE o.trader=? AND u.player=?", rs -> new long[]{rs.getLong(1), rs.getLong(2)}, trader, p.toString())) m.put(r[0], r[1]);
            return m;
        });
    }

    public CompletableFuture<Long> duplicate(long offerId) {
        return pl.db().tx(tx -> Sql.insert(tx, "INSERT INTO trader_offers(trader,cost_item,cost_item_amt,cost_item2,cost_item2_amt,cost_money,cost_currency,res_item,res_item_amt,res_money,res_currency,max_uses,global_stock,enabled,sort,cooldown_sec,permission,command) "
                + "SELECT trader,cost_item,cost_item_amt,cost_item2,cost_item2_amt,cost_money,cost_currency,res_item,res_item_amt,res_money,res_currency,max_uses,global_stock,enabled,"
                + "(SELECT COALESCE(MAX(sort),0)+1 FROM trader_offers t2 WHERE t2.trader=o.trader),cooldown_sec,permission,command FROM trader_offers o WHERE o.id=?", offerId));
    }

    public CompletableFuture<Void> move(String trader, long offerId, int delta) {
        return pl.db().tx(tx -> {
            List<Long> ids = new java.util.ArrayList<>(Sql.list(tx, "SELECT id FROM trader_offers WHERE trader=? ORDER BY sort, id", rs -> rs.getLong(1), trader));
            int i = ids.indexOf(offerId);
            int j = i + delta;
            if (i < 0 || j < 0 || j >= ids.size()) return null;
            java.util.Collections.swap(ids, i, j);
            for (int k = 0; k < ids.size(); k++) Sql.exec(tx, "UPDATE trader_offers SET sort=? WHERE id=?", k, ids.get(k));
            return null;
        });
    }

    public CompletableFuture<Void> create(String actor, String id, String name) {
        return pl.db().tx(tx -> {
            if (Sql.count(tx, "SELECT COUNT(*) FROM traders WHERE id=?", id) > 0) throw new EcoException("trader-exists");
            Sql.exec(tx, "INSERT INTO traders(id,name,icon,ui) VALUES(?,?,'VILLAGER_SPAWN_EGG','AUTO')", id, name);
            Audit.log(tx, actor, "trader.create", id, name);
            return null;
        });
    }

    public CompletableFuture<Void> delete(String actor, String id) {
        return pl.db().tx(tx -> {
            ClusterJobGuard guard = ClusterJobGuard.acquire(tx, pl, "traders:bindings");
            if (guard == null) throw new IllegalStateException("Trader bindings are being changed on another server");
            try (guard) {
            Sql.list(tx, tx.dialect().selectForUpdate(
                            "SELECT id FROM trader_offers WHERE trader=? ORDER BY id"),
                    rs -> rs.getLong(1), id);
            Sql.exec(tx, "DELETE FROM trader_uses WHERE offer_id IN (SELECT id FROM trader_offers WHERE trader=?)", id);
            Sql.exec(tx, "DELETE FROM trader_offers WHERE trader=?", id);
            Sql.exec(tx, "DELETE FROM trader_bindings WHERE trader=?", id);
            Sql.exec(tx, "DELETE FROM traders WHERE id=?", id);
            Audit.log(tx, actor, "trader.delete", id, "");
            ClusterEvents.publish(tx, pl, "TRADER_BINDINGS_RELOAD", "");
            return null;
            }
        }).thenAccept(v -> bindings.values().removeIf(t -> t.equals(id)));
    }

    public CompletableFuture<Long> newOffer(String trader) {
        String cur = pl.currencies().defId();
        return pl.db().tx(tx -> Sql.insert(tx, "INSERT INTO trader_offers(trader,cost_currency,res_currency,sort) VALUES(?,?,?,?)", trader, cur, cur,
                (int) Sql.count(tx, "SELECT COUNT(*) FROM trader_offers WHERE trader=?", trader)));
    }

    public CompletableFuture<Void> bind(String actor, String key, String trader) {
        return pl.db().tx(tx -> {
            ClusterJobGuard guard = ClusterJobGuard.acquire(tx, pl, "traders:bindings");
            if (guard == null) throw new IllegalStateException("Trader bindings are being changed on another server");
            try (guard) {
            Sql.execUpsert(tx, "INSERT INTO trader_bindings(npc_key,trader) VALUES(?,?)",
                    "npc_key", new String[]{"trader"}, key, trader);
            Audit.log(tx, actor, "trader.bind", trader, key);
            ClusterEvents.publish(tx, pl, "TRADER_BINDINGS_RELOAD", "");
            return null;
            }
        }).thenAccept(v -> bindings.put(key, trader));
    }

    public CompletableFuture<Void> unbind(String key) {
        return pl.db().tx(tx -> {
            ClusterJobGuard guard = ClusterJobGuard.acquire(tx, pl, "traders:bindings");
            if (guard == null) throw new IllegalStateException("Trader bindings are being changed on another server");
            try (guard) {
            Sql.exec(tx, "DELETE FROM trader_bindings WHERE npc_key=?", key);
            ClusterEvents.publish(tx, pl, "TRADER_BINDINGS_RELOAD", "");
            return null;
            }
        }).thenAccept(v -> bindings.remove(key));
    }

    private static boolean has(String item, int amt) { return item != null && amt > 0; }

    /** Executes one trade. Cost items are removed first (main thread) and returned if the transaction fails. */
    public CompletableFuture<Void> execute(Player p, long offerId) {
        return execute(p, offerId, UUID.randomUUID().toString());
    }

    /** Reuse operationId to safely retry the same trade after an uncertain response. */
    public CompletableFuture<Void> execute(Player p, long offerId, String operationId) {
        if (p == null || operationId == null || operationId.isBlank() || operationId.length() > 80) {
            return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        }
        UUID id = p.getUniqueId();
        String name = p.getName();
        String fingerprint = OperationStore.fingerprint("TRADER_EXECUTE", id.toString(), Long.toString(offerId));
        return pl.db().read(tx -> OperationStore.committed(tx, operationId, "TRADER_EXECUTE", fingerprint))
                .thenCompose(alreadyCompleted -> {
                    if (alreadyCompleted) return CompletableFuture.completedFuture(null);
                    return offer(offerId).thenCompose(o -> {
                        if (o == null || !o.enabled()) return CompletableFuture.failedFuture(new EcoException("trade-gone"));
                        CompletableFuture<Void> gate = new CompletableFuture<>();
                        com.minesource.economy.core.Tasks.sync(() -> {
                            if (o.permission() != null && !o.permission().isBlank()
                                    && !p.hasPermission(o.permission()) && !p.hasPermission("sourceeconomy.trader.admin")) {
                                gate.completeExceptionally(new EcoException("no-permission"));
                                return;
                            }
                            ItemStack t1 = has(o.costItem(), o.costItemAmt()) ? Inv.decode(o.costItem()) : null;
                            ItemStack t2 = has(o.costItem2(), o.costItem2Amt()) ? Inv.decode(o.costItem2()) : null;
                            if (has(o.costItem(), o.costItemAmt()) && t1 == null
                                    || has(o.costItem2(), o.costItem2Amt()) && t2 == null) {
                                gate.completeExceptionally(new EcoException("item-data-corrupt"));
                                return;
                            }
                            List<ItemOperation> operations = new ArrayList<>();
                            try {
                                if (t1 != null && t2 != null && t1.isSimilar(t2)) {
                                    operations.add(Mailbox.prepareRemoval(p, t1,
                                            Math.addExact(o.costItemAmt(), o.costItem2Amt()), "trader-cost"));
                                } else {
                                    if (t1 != null) operations.add(Mailbox.prepareRemoval(p, t1, o.costItemAmt(), "trader-cost"));
                                    if (t2 != null) operations.add(Mailbox.prepareRemoval(p, t2, o.costItem2Amt(), "trader-cost"));
                                }
                            } catch (RuntimeException | LinkageError reservationError) {
                                for (ItemOperation operation : operations) Mailbox.refundItemOperation(operation);
                                gate.completeExceptionally(reservationError);
                                return;
                            }
                            run(id, name, o, operations, operationId).whenComplete((applied, error) -> {
                                if (error != null || !Boolean.TRUE.equals(applied)) {
                                    for (ItemOperation operation : operations) Mailbox.refundItemOperation(operation);
                                }
                                if (error != null) gate.completeExceptionally(Db_unwrap(error));
                                else gate.complete(null);
                            });
                        });
                        return gate;
                    });
                });
    }

    private static Throwable Db_unwrap(Throwable t) { return com.minesource.economy.core.Db.unwrap(t); }

    private CompletableFuture<Boolean> run(UUID id, String playerName, Offer pre,
                                           List<ItemOperation> operations, String operationId) {
        return pl.db().tx(tx -> {
            String fingerprint = OperationStore.fingerprint("TRADER_EXECUTE", id.toString(), Long.toString(pre.id()));
            if (!OperationStore.begin(tx, operationId, "TRADER_EXECUTE", fingerprint)) return false;

            Offer o = Sql.one(tx, tx.dialect().selectForUpdate("SELECT * FROM trader_offers WHERE id=?"), TraderService::offer, pre.id());
            if (o == null || !o.enabled()) throw new EcoException("trade-gone");
            Trader t = Sql.one(tx, "SELECT * FROM traders WHERE id=?", TraderService::trader, o.trader());
            if (t == null || !t.enabled()) throw new EcoException("trade-gone");

            long now = Sql.now(tx);
            long[] use = Sql.one(tx, "SELECT uses,last_use FROM trader_uses WHERE offer_id=? AND player=?",
                    rs -> new long[]{rs.getLong(1), rs.getLong(2)}, o.id(), id.toString());
            if (o.maxUses() > 0 && use != null && use[0] >= o.maxUses()) throw new EcoException("trade-limit");
            if (o.cooldownSec() > 0 && use != null && use[1] > 0 && now - use[1] < o.cooldownSec() * 1000L) {
                throw new EcoException("trade-cooldown",
                        com.minesource.economy.core.Fmt.duration(o.cooldownSec() * 1000L - (now - use[1])));
            }
            if (o.globalStock() == 0) throw new EcoException("out-of-stock");

            if (o.costMoney() != null && o.costMoney().signum() > 0) {
                Ledger.transferOnce(tx, Acct.player(id), Acct.SYSTEM, o.costCur(), o.costMoney(),
                        "TRADER_COST", "offer " + o.id(), operationId + ":cost");
            }
            if (o.resMoney() != null && o.resMoney().signum() > 0) {
                Ledger.transferOnce(tx, Acct.SYSTEM, Acct.player(id), o.resCur(), o.resMoney(),
                        "TRADER_REWARD", "offer " + o.id(), operationId + ":money-reward");
            }
            if (o.resItem() != null && o.resItemAmt() > 0) {
                Mailbox.add(tx, id, o.resItem(), o.resItemAmt(), "trader:" + t.name(), operationId + ":item-reward");
            }

            Sql.execUpsertIncrement(tx,
                    "INSERT INTO trader_uses(offer_id,player,uses,last_use) VALUES(?,?,1,?)",
                    "offer_id,player", new String[]{"uses"}, new String[]{"last_use"},
                    o.id(), id.toString(), now);
            if (o.globalStock() > 0) Sql.exec(tx, "UPDATE trader_offers SET global_stock=global_stock-1 WHERE id=?", o.id());

            if (o.command() != null && !o.command().isBlank()) {
                String[] cmds = o.command().split("\\s*\\|\\|\\s*");
                int ordinal = 0;
                for (String command : cmds) {
                    String line = command.trim();
                    if (line.isEmpty()) continue;
                    Sql.execIgnore(tx,
                            "INSERT INTO trader_command_deliveries(operation_id,ordinal,player,player_name,command,state,attempts,next_attempt,last_error,delivered_at) "
                                    + "VALUES(?,?,?,?,?,'PENDING',0,0,'',0)",
                            "operation_id,ordinal", operationId, ordinal++, id.toString(), playerName, line);
                }
            }
            for (ItemOperation operation : operations) Mailbox.commitItemOperation(tx, operation);
            Audit.log(tx, playerName, "trader.trade", o.trader(), "offer " + o.id());
            OperationStore.complete(tx, operationId, "completed");
            return true;
        });
    }

    /**
     * Resumes durable command rewards. Delivery is at-least-once: include %operation%
     * (or {operation}) in commands whose target plugin supports deduplication.
     */
    public void dispatchCommandDeliveries() {
        if (!pl.isEnabled()) return;
        pl.db().tx(tx -> {
            long now = Sql.now(tx);
            long leaseUntil = now + 60_000L;
            long presenceCutoff = now - 120_000L;
            String serverId = pl.clusterServerId();
            List<CommandDelivery> candidates = Sql.list(tx,
                    "SELECT d.id,d.operation_id,d.ordinal,d.player,d.player_name,d.command,d.attempts "
                            + "FROM trader_command_deliveries d WHERE d.state='PENDING' AND d.next_attempt<=? "
                            + "AND (d.lease_until=0 OR d.lease_until<=?) "
                            + "AND NOT EXISTS (SELECT 1 FROM cluster_player_presence p WHERE p.player_uuid=d.player "
                            + "AND p.heartbeat_at>? AND p.server_id<>?) ORDER BY d.id LIMIT 20",
                    rs -> new CommandDelivery(rs.getLong(1), rs.getString(2), rs.getInt(3), rs.getString(4),
                            rs.getString(5), rs.getString(6), rs.getInt(7)), now, now, presenceCutoff, serverId);
            List<CommandDelivery> claimed = new ArrayList<>();
            for (CommandDelivery candidate : candidates) {
                int changed = Sql.exec(tx,
                        "UPDATE trader_command_deliveries SET lease_owner=?,lease_until=? "
                                + "WHERE id=? AND state='PENDING' AND next_attempt<=? "
                                + "AND (lease_until=0 OR lease_until<=?) "
                                + "AND NOT EXISTS (SELECT 1 FROM cluster_player_presence p "
                                + "WHERE p.player_uuid=trader_command_deliveries.player "
                                + "AND p.heartbeat_at>? AND p.server_id<>?)",
                        commandWorkerId, leaseUntil, candidate.id(), now, now, presenceCutoff, serverId);
                if (changed == 1) claimed.add(candidate);
            }
            return claimed;
        }).whenComplete((pending, error) -> {
            if (error != null) {
                pl.getLogger().log(java.util.logging.Level.WARNING,
                        "No se pudo reclamar la cola de comandos de comerciantes.",
                        com.minesource.economy.core.Db.unwrap(error));
                return;
            }
            Tasks.sync(() -> {
                if (!pl.isEnabled()) return;
                for (CommandDelivery delivery : pending) dispatchCommandDelivery(delivery);
            });
        });
    }

    private void dispatchCommandDelivery(CommandDelivery delivery) {
        if (!commandDispatching.add(delivery.id())) return;
        String failure = null;
        try {
            String line = delivery.command().trim()
                    .replace("%player%", delivery.playerName()).replace("{player}", delivery.playerName())
                    .replace("%operation%", delivery.operationId() + ":" + delivery.ordinal())
                    .replace("{operation}", delivery.operationId() + ":" + delivery.ordinal())
                    .replace("%operation_id%", delivery.operationId());
            if (line.startsWith("/")) line = line.substring(1);
            if (line.isEmpty() || !org.bukkit.Bukkit.dispatchCommand(org.bukkit.Bukkit.getConsoleSender(), line)) {
                failure = "command-not-handled";
            }
        } catch (RuntimeException | LinkageError dispatchError) {
            failure = dispatchError.getClass().getSimpleName() + ": " + String.valueOf(dispatchError.getMessage());
        }

        if (failure == null) {
            pl.db().tx(tx -> {
                long now = Sql.now(tx);
                return Sql.exec(tx,
                        "UPDATE trader_command_deliveries SET state='DELIVERED',delivered_at=?,last_error='',"
                                + "lease_owner='',lease_until=0 "
                                + "WHERE id=? AND state='PENDING' AND lease_owner=? AND lease_until>=?",
                        now, delivery.id(), commandWorkerId, now);
            }).whenComplete((changed, error) -> {
                commandDispatching.remove(delivery.id());
                if (error != null) pl.getLogger().log(java.util.logging.Level.SEVERE,
                        "El comando de comerciante se ejecutó, pero no se pudo guardar el recibo; puede repetirse. delivery="
                                + delivery.id(), com.minesource.economy.core.Db.unwrap(error));
                else if (changed == 0) pl.getLogger().warning(
                        "El comando de comerciante se ejecutó, pero perdió su lease antes de confirmar el recibo. delivery="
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
                    "UPDATE trader_command_deliveries SET attempts=?,next_attempt=?,last_error=?,"
                            + "lease_owner='',lease_until=0 "
                            + "WHERE id=? AND state='PENDING' AND lease_owner=? AND lease_until>=?",
                    attempts, now + delay, detail, delivery.id(), commandWorkerId, now);
            return changed;
        }).whenComplete((changed, error) -> {
            commandDispatching.remove(delivery.id());
            if (error != null) pl.getLogger().log(java.util.logging.Level.SEVERE,
                    "No se pudo registrar el fallo de comando de comerciante. delivery=" + delivery.id(),
                    com.minesource.economy.core.Db.unwrap(error));
            else if (changed == 1 && (attempts == 1 || attempts % 10 == 0)) pl.getLogger().warning(
                    "Comando de comerciante pendiente (intento " + attempts + ", delivery=" + delivery.id() + "): " + detail);
        });
    }

    public String describeCost(Offer o) {
        StringBuilder sb = new StringBuilder();
        if (o.costItem() != null && o.costItemAmt() > 0) {
            ItemStack it = Inv.decode(o.costItem());
            sb.append(o.costItemAmt()).append("x ").append(it == null ? "?" : Inv.name(it));
        }
        if (o.costItem2() != null && o.costItem2Amt() > 0) {
            ItemStack it2 = Inv.decode(o.costItem2());
            if (sb.length() > 0) sb.append(" + ");
            sb.append(o.costItem2Amt()).append("x ").append(it2 == null ? "?" : Inv.name(it2));
        }
        if (o.costMoney() != null && o.costMoney().signum() > 0) {
            if (sb.length() > 0) sb.append(" + ");
            sb.append(Money.fmt(o.costCur(), o.costMoney()));
        }
        return sb.length() == 0 ? "Gratis" : sb.toString();
    }

    public String describeResult(Offer o) {
        StringBuilder sb = new StringBuilder();
        if (o.resItem() != null && o.resItemAmt() > 0) {
            ItemStack it = Inv.decode(o.resItem());
            sb.append(o.resItemAmt()).append("x ").append(it == null ? "?" : Inv.name(it));
        }
        if (o.resMoney() != null && o.resMoney().signum() > 0) {
            if (sb.length() > 0) sb.append(" + ");
            sb.append(Money.fmt(o.resCur(), o.resMoney()));
        }
        if (o.command() != null && !o.command().isBlank()) {
            if (sb.length() > 0) sb.append(" + ");
            sb.append("Recompensa especial");
        }
        return sb.length() == 0 ? "Nada" : sb.toString();
    }
}
