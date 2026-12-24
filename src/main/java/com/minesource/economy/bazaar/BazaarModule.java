package com.minesource.economy.bazaar;

import com.minesource.economy.core.Cmds;
import com.minesource.economy.core.Module;
import org.bukkit.entity.Player;

public final class BazaarModule extends Module {
    private BazaarMenus menus;
    private BazaarService svc;

    public BazaarService service() { return svc; }

    @Override public String id() { return "bazaar"; }
    @Override public String title() { return "&eBazaar"; }
    @Override public String icon() { return "BARREL"; }
    @Override public String description() { return "Órdenes de compra/venta con libro de órdenes"; }

    @Override
    public void enable() {
        svc = new BazaarService(pl);
        try { svc.seed(); svc.loadCache(); } catch (Exception e) { pl.getLogger().warning("Bazaar cache: " + e); }
        menus = new BazaarMenus(pl, svc);
        Cmds.register(pl, "bazaar", "sourceeconomy.use", true, (s, a) -> open((Player) s, ((Player) s)::closeInventory));
    }

    @Override
    public java.util.concurrent.CompletableFuture<Void> onClusterEvent(
            com.minesource.economy.core.ClusterOutboxEvent event) {
        return svc != null && "BAZAAR_CACHE_RELOAD".equals(event.eventType())
                ? svc.reloadCache() : java.util.concurrent.CompletableFuture.completedFuture(null);
    }

    @Override
    public java.util.concurrent.CompletableFuture<Void> onClusterReconnect() {
        return svc == null ? java.util.concurrent.CompletableFuture.completedFuture(null) : svc.reloadCache();
    }

    @Override
    public void open(Player p, Runnable back) { menus.main(p, back); }
}
