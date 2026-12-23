package com.minesource.economy.bank;

import com.minesource.economy.core.Cmds;
import com.minesource.economy.core.Module;
import com.minesource.economy.core.Tasks;
import org.bukkit.entity.Player;

public final class BankModule extends Module {
    private BankMenus menus;
    private BankService svc;

    public BankService service() { return svc; }

    @Override public String id() { return "bank"; }
    @Override public String title() { return "&6Banco"; }
    @Override public String icon() { return "GOLD_BLOCK"; }
    @Override public String description() { return "Cuentas personales y compartidas con intereses"; }

    @Override
    public void enable() {
        svc = new BankService(pl);
        menus = new BankMenus(pl, svc);
        long min = Math.max(1440L, Math.min(525600L,
                pl.getConfig().getLong("bank.interest.interval-minutes", 1440L)));
        pl.track(Tasks.timer(min * 1200L, min * 1200L, svc::payInterest));
        Cmds.register(pl, "bank", "sourceeconomy.use", true, (s, a) -> open((Player) s, ((Player) s)::closeInventory));
    }

    @Override
    public void open(Player p, Runnable back) { menus.main(p, back); }
}
