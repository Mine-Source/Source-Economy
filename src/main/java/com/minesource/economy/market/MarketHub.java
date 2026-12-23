package com.minesource.economy.market;

import com.minesource.economy.core.SourceEconomyPlugin;
import com.minesource.economy.core.Tasks;

/** Shared service/menus for the Shop and Markets modules (the shop is a flagged market). */
public final class MarketHub {
    private static MarketHub instance;
    public final MarketService service;
    public final MarketMenus menus;

    private MarketHub(SourceEconomyPlugin pl) {
        service = new MarketService(pl);
        menus = new MarketMenus(pl, service);
    }

    /** Clears plugin-owned singleton state when the owning plugin is disabled. */
    public static synchronized void reset() { instance = null; }

    public static synchronized MarketHub of(SourceEconomyPlugin pl) {
        if (instance == null) {
            instance = new MarketHub(pl);
            try { instance.service.seedShop(); } catch (Exception e) { pl.getLogger().warning("Shop seed failed: " + e); }
            pl.track(Tasks.timer(1200L, 1200L, () -> instance.service.rotate()));
        }
        return instance;
    }
}
