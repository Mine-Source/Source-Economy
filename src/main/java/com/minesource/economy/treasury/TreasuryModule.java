package com.minesource.economy.treasury;

import com.minesource.economy.core.Cmds;
import com.minesource.economy.core.Module;
import com.minesource.economy.core.Tasks;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.player.PlayerJoinEvent;

public final class TreasuryModule extends Module implements Listener {
    private TreasuryService svc;
    private TreasuryMenus menus;

    @Override public String id() { return "treasury"; }
    @Override public String title() { return "&6Tesorería"; }
    @Override public String icon() { return "GOLD_BLOCK"; }
    @Override public String description() { return "Impuestos, presupuestos, subsidios, recompensas y proyectos"; }

    public TreasuryService service() { return svc; }

    @Override
    public void enable() {
        svc = new TreasuryService(pl);
        menus = new TreasuryMenus(pl, svc);
        svc.reloadRewards();
        pl.getServer().getPluginManager().registerEvents(this, pl);
        pl.track(Tasks.timer(1200L, 1200L, svc::paySubsidies));
        pl.track(Tasks.timer(1200L, 1200L, svc::resolveProjects));
        long hours = pl.getConfig().getLong("treasury.wealth-tax-interval-hours", 24);
        if (hours > 0) pl.track(Tasks.timer(hours * 72000L, hours * 72000L, svc::wealthTax));
        Cmds.register(pl, "treasury", "sourceeconomy.use", true, (s, a) -> open((Player) s, ((Player) s)::closeInventory));
    }

    @Override
    public java.util.concurrent.CompletableFuture<Void> onClusterEvent(
            com.minesource.economy.core.ClusterOutboxEvent event) {
        return svc != null && "TREASURY_REWARDS_RELOAD".equals(event.eventType())
                ? svc.reloadRewards() : java.util.concurrent.CompletableFuture.completedFuture(null);
    }

    @Override
    public java.util.concurrent.CompletableFuture<Void> onClusterReconnect() {
        return svc == null ? java.util.concurrent.CompletableFuture.completedFuture(null) : svc.reloadRewards();
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        Player player = e.getPlayer();
        pl.whenClusterReady(() -> Tasks.later(60L, () -> {
            if (player.isOnline()) svc.trigger(player, "JOIN", "");
        }));
    }

    @EventHandler
    public void onKill(EntityDeathEvent e) {
        Player k = e.getEntity().getKiller();
        if (k != null && !(e.getEntity() instanceof Player)) svc.trigger(k, "KILL_MOB", e.getEntityType().name());
    }

    @EventHandler(ignoreCancelled = true)
    public void onBreak(BlockBreakEvent e) { svc.trigger(e.getPlayer(), "BREAK", e.getBlock().getType().name()); }

    @Override
    public void open(Player p, Runnable back) { menus.main(p, back); }
}
