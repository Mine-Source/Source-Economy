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
        List<String> online = Bukkit.getOnlinePlayers().stream()
                .map(player -> player.getUniqueId().toString()).toList();
        if (online.isEmpty()) return;
        pl.db().tx(tx -> {
            long now = Sql.now(tx);
            for (String uuid : online) {
                Sql.exec(tx, "UPDATE players SET last_seen=? WHERE uuid=? AND last_seen<?",
                        now, uuid, now - 30_000L);
            }
            return null;
        });
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent e) { prepare(e.getPlayer()); }

    public void prepare(Player p) {
        UUID id = p.getUniqueId();
        String playerName = p.getName();
        Acct a = Acct.player(id);
        pl.db().tx(tx -> {
            Players.touch(tx, id, playerName);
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
        pl.db().tx(tx -> { Sql.exec(tx, "UPDATE players SET last_seen=? WHERE uuid=?", Sql.now(tx), uid); return null; });
    }

    public void prepareAll() { for (Player p : Bukkit.getOnlinePlayers()) prepare(p); }
}
