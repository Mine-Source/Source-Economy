package com.minesource.economy.pshop;

import com.minesource.economy.core.Cmds;
import com.minesource.economy.core.Module;
import org.bukkit.entity.Player;

public final class PShopModule extends Module {
    private PShopMenus menus;

    @Override public String id() { return "playershops"; }
    @Override public String title() { return "&aTiendas de jugadores"; }
    @Override public String icon() { return "CHEST_MINECART"; }
    @Override public String description() { return "Crea tu tienda con precios y stock"; }

    @Override
    public void enable() {
        menus = new PShopMenus(pl, new PShopService(pl));
        Cmds.register(pl, "pshop", "sourceeconomy.use", true, (s, a) -> open((Player) s, ((Player) s)::closeInventory));
    }

    @Override
    public void open(Player p, Runnable back) { menus.list(p, back); }
}
