package com.minesource.economy.vault;

import com.minesource.economy.core.Cmds;
import com.minesource.economy.core.Module;
import com.minesource.economy.core.Msg;
import com.minesource.economy.core.Players;
import com.minesource.economy.core.Tasks;
import java.util.UUID;
import org.bukkit.entity.Player;

/** /vault: Hypixel-style personal storage with unlockable pages. */
public final class VaultModule extends Module {
    private VaultService svc;

    @Override public String id() { return "vault"; }
    @Override public String title() { return "&5Bóveda"; }
    @Override public String icon() { return "ENDER_CHEST"; }
    @Override public String description() { return "Guarda tus objetos en páginas seguras"; }
    @Override public String permission() { return "sourceeconomy.vault.use"; }

    @Override
    public void enable() {
        svc = new VaultService(pl);
        Cmds.register(pl, "vault", "sourceeconomy.vault.use", true, (s, a) -> {
            Player p = (Player) s;
            if (a.length == 0 || a[0].equalsIgnoreCase(p.getName())) { open(p, p::closeInventory); return; }
            if (!p.hasPermission("sourceeconomy.vault.admin")) { Msg.send(p, "no-permission"); return; }
            pl.db().read(tx -> Players.require(tx, a[0])).whenComplete((ref, t) -> Tasks.sync(() -> {
                if (t != null) { Msg.error(p, t); return; }
                svc.auditView(p.getName(), ref.uuid());
                new VaultMenu(pl, svc, p, ref.uuid(), ref.name(), p::closeInventory).open();
            }));
        }, (s, a) -> a.length == 1 && s.hasPermission("sourceeconomy.vault.admin") ? Cmds.players(a[0]) : null);
    }

    @Override
    public void disable() { VaultMenu.flushAll(); }

    @Override
    public void open(Player p, Runnable back) {
        UUID id = p.getUniqueId();
        new VaultMenu(pl, svc, p, id, p.getName(), back).open();
    }
}
