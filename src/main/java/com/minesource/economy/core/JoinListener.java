package com.minesource.economy.core;

import java.math.BigDecimal;
import java.util.UUID;
import java.util.List;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;

/** Registers players, grants starting balances, warms the balance cache and delivers pending items. */
public final class JoinListener implements Listener {
    private final SourceEconomyPlugin pl;

    public JoinListener(SourceEconomyPlugin pl) {
        this.pl = pl;
        pl.track(Tasks.timer(1200L, 1200L, this::touchOnlinePlayers));
    }

    /** Keeps shared last_seen accurate for players online on any cluster node. */
    private void touchOnlinePlayers() {
        if (pl.clusterEnabled() && !pl.clusterOperationsReady()) return;
        List<String> online = Bukkit.getOnlinePlayers().stream()
                .map(player -> player.getUniqueId().toString()).toList();
        if (online.isEmpty()) return;
        boolean clustered = pl.clusterEnabled();
        String serverId = pl.clusterServerId();
        pl.db().tx(tx -> {
            long now = Sql.now(tx);
            for (String uuid : online) {
                Sql.exec(tx, "UPDATE players SET last_seen=? WHERE uuid=? AND last_seen<?",
                        now, uuid, now - 30_000L);
                if (clustered) {
                    // Refresh only our current ownership. If the row disappeared during a
                    // transfer/recovery, insert it only when absent; never overwrite another node.
                    int refreshed = Sql.exec(tx,
                            "UPDATE cluster_player_presence SET heartbeat_at=? WHERE player_uuid=? AND server_id=?",
                            now, uuid, serverId);
                    if (refreshed == 0) {
                        Sql.execIgnore(tx,
                                "INSERT INTO cluster_player_presence(player_uuid,server_id,heartbeat_at) VALUES(?,?,?)",
                                "player_uuid", uuid, serverId, now);
                    }
                }
            }
            return null;
        });
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent e) { prepare(e.getPlayer()); }

    public void prepare(Player p) {
        if (pl.clusterEnabled() && !pl.clusterOperationsReady()) {
            pl.whenClusterReady(() -> { if (p.isOnline()) prepare(p); });
            return;
        }
        UUID id = p.getUniqueId();
        String playerName = p.getName();
        Acct a = Acct.player(id);
        pl.db().tx(tx -> {
            Players.touch(tx, id, playerName);
            if (pl.clusterEnabled()) {
                Sql.execUpsert(tx,
                        "INSERT INTO cluster_player_presence(player_uuid,server_id,heartbeat_at) VALUES(?,?,?)",
                        "player_uuid", new String[]{"server_id", "heartbeat_at"}, id.toString(),
                        pl.clusterServerId(), Sql.now(tx));
            }
            for (Currency c : pl.currencies().all()) {
                long has = Sql.count(tx, "SELECT COUNT(*) FROM balances WHERE owner_type='PLAYER' AND owner_id=? AND currency=?", id.toString(), c.id());
                if (has == 0) {
                    if (c.startBalance().signum() > 0) Ledger.transfer(tx, Acct.SYSTEM, a, c.id(), c.startBalance(), "START", "starting balance");
                    else Ledger.set(tx, a, c.id(), BigDecimal.ZERO);
                } else {
                    Ledger.add(tx, a, c.id(), BigDecimal.ZERO);
                }
            }
            return null;
        }).whenComplete((r, t) -> Tasks.sync(() -> { if (p.isOnline()) { Mailbox.deliver(p); Notify.flush(p); } }));
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        String prefix = "PLAYER:" + e.getPlayer().getUniqueId() + ":";
        Ledger.CACHE.keySet().removeIf(k -> k.startsWith(prefix));
        String uid = e.getPlayer().getUniqueId().toString();
        String serverId = pl.getConfig().getString("database.cluster.server-id", "local").trim();
        boolean clustered = pl.getConfig().getBoolean("database.cluster.enabled", false);
        Runnable cleanup = () -> {
            if (Bukkit.getPlayer(UUID.fromString(uid)) != null) return;
            pl.db().tx(tx -> {
                Sql.exec(tx, "UPDATE players SET last_seen=? WHERE uuid=?", Sql.now(tx), uid);
                if (clustered) Sql.exec(tx, "DELETE FROM cluster_player_presence WHERE player_uuid=? AND server_id=?", uid, serverId);
                return null;
            });
        };
        if (clustered && !pl.clusterOperationsReady()) pl.whenClusterReady(cleanup);
        else cleanup.run();
    }

    public void prepareAll() { for (Player p : Bukkit.getOnlinePlayers()) prepare(p); }
}
