package com.minesource.economy.sinks;

import com.minesource.economy.core.Acct;
import com.minesource.economy.core.Charge;
import com.minesource.economy.core.EcoException;
import com.minesource.economy.core.Ledger;
import com.minesource.economy.core.Module;
import com.minesource.economy.core.Money;
import com.minesource.economy.core.OperationStore;
import com.minesource.economy.core.Msg;
import com.minesource.economy.core.Notify;
import com.minesource.economy.core.Sql;
import com.minesource.economy.core.ClusterJobGuard;
import com.minesource.economy.core.Tasks;
import com.minesource.economy.core.Tx;
import com.minesource.economy.company.CompanyService;
import com.minesource.economy.gui.Btn;
import com.minesource.economy.gui.ButtonMenu;
import com.minesource.economy.gui.Items;
import com.minesource.economy.gui.Prompt;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.inventory.AnvilInventory;
import org.bukkit.inventory.view.AnvilView;
import org.bukkit.inventory.ItemStack;

/** Money sinks that keep long-term inflation under control: anvil fee, upkeep of shops/companies, inactivity decay. */
public final class SinksModule extends Module implements Listener {
    private SinkSettings set;
    private final Set<String> onlinePlayers = ConcurrentHashMap.newKeySet();

    @Override public String id() { return "sinks"; }
    @Override public String title() { return "&cSumideros"; }
    @Override public String icon() { return "LAVA_BUCKET"; }
    @Override public String description() { return "Tarifas y mantenimiento que retiran dinero de la economía"; }
    @Override public String permission() { return "sourceeconomy.admin"; }

    @Override
    public void enable() {
        set = new SinkSettings(pl);
        pl.getServer().getPluginManager().registerEvents(this, pl);
        for (Player player : Bukkit.getOnlinePlayers()) onlinePlayers.add(player.getUniqueId().toString());
        long min = Math.max(5L, Math.min(1_440L, pl.getConfig().getLong("sinks.interval-minutes", 60L)));
        pl.track(Tasks.timer(min * 1200L, min * 1200L, () -> run(min)));
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        onlinePlayers.add(event.getPlayer().getUniqueId().toString());
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        onlinePlayers.remove(event.getPlayer().getUniqueId().toString());
    }

    private Acct dest() { return set.burn() ? Acct.SYSTEM : Acct.TREASURY; }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onAnvil(InventoryClickEvent e) {
        if (!pl.getConfig().getBoolean("sinks.enabled", false)) return;
        if (!(e.getWhoClicked() instanceof Player p)) return;
        if (!(e.getClickedInventory() instanceof AnvilInventory ai) || e.getSlot() != 2) return;
        ItemStack res = ai.getItem(2);
        if (res == null || res.getType() == Material.AIR) return;
        if (p.hasPermission("sourceeconomy.sinks.bypass")) return;
        BigDecimal per = set.dec("anvil.per-level");
        if (e.getCursor() != null && e.getCursor().getType() != Material.AIR && !e.isShiftClick()) return;
        if (!(e.getView() instanceof AnvilView anvilView)) return;
        int levels = anvilView.getRepairCost();
        if (per.signum() <= 0 || levels <= 0) return;
        BigDecimal fee = per.multiply(BigDecimal.valueOf(levels));
        String cur = pl.currencies().defId();
        if (!Charge.take(p, cur, fee, dest(), "SINK_ANVIL", "yunque"))  {
            e.setCancelled(true);
            Msg.send(p, "sink-anvil-short", Money.fmt(cur, fee));
            return;
        }
        Msg.send(p, "sink-anvil-paid", Money.fmt(cur, fee));
    }

    /** Periodic job: prorated upkeep and inactivity decay. Runs on the main thread, writes on the DB thread. */
    private void run(long intervalMin) {
        if (!pl.getConfig().getBoolean("sinks.enabled", false)) return;
        BigDecimal frac = BigDecimal.valueOf(intervalMin).divide(BigDecimal.valueOf(1440), 8, RoundingMode.HALF_UP);
        BigDecimal shopFee = set.dec("shop.per-day").multiply(frac);
        BigDecimal compFee = set.dec("company.per-day").multiply(frac);
        BigDecimal dailyDecay = set.dec("inactivity.percent-per-day")
                .max(BigDecimal.ZERO).min(BigDecimal.valueOf(100));
        BigDecimal decayPct = dailyDecay.multiply(frac).min(BigDecimal.valueOf(100));
        long inactivityDays = Math.max(0L, Math.min(36_500L, set.dec("inactivity.days").longValue()));
        BigDecimal exempt = set.dec("inactivity.exempt-below").max(BigDecimal.ZERO);
        Acct dest = dest();
        int batchSize = Math.max(100, Math.min(10000, pl.getConfig().getInt("sinks.inactivity.batch-size", 5000)));
        pl.db().tx(tx -> {
            ClusterJobGuard guard = ClusterJobGuard.acquire(tx, pl, "sinks:run");
            if (guard == null) return null;
            try (guard) {
            long databaseNow = Sql.now(tx);
            long periodKey = Math.floorDiv(databaseNow, Math.max(1L, intervalMin) * 60_000L);
            // The grace window covers the cross-node online-presence heartbeat.
            long cutoff = databaseNow - inactivityDays * 86_400_000L - 120_000L;
            String periodOperationId = "sinks-period:" + intervalMin + ":" + periodKey;
            String periodFingerprint = OperationStore.fingerprint("SINKS_PERIOD",
                    Long.toString(intervalMin), Long.toString(periodKey));
            if (!OperationStore.begin(tx, periodOperationId, "SINKS_PERIOD", periodFingerprint)) return null;
            if (shopFee.signum() > 0) {
                for (String[] s : Sql.list(tx, "SELECT id,owner,name,currency FROM pshops WHERE open=1", rs -> new String[]{rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)})) {
                    UUID owner = null;
                    Tx.Mark mark = tx.savepoint("sinkshop");
                    try {
                        owner = UUID.fromString(s[1]);
                        BigDecimal fee = Money.scale(s[3], shopFee);
                        if (fee.signum() <= 0) { tx.release(mark); continue; }
                        Ledger.transferOnce(tx, Acct.player(owner), dest, s[3], fee,
                                "SINK_SHOP_UPKEEP", s[2], "sink-shop:" + intervalMin + ":" + periodKey + ":" + s[0]);
                        tx.release(mark);
                    } catch (RuntimeException ex) {
                        tx.rollbackTo(mark);
                        Sql.exec(tx, "UPDATE pshops SET open=0 WHERE id=?", s[0]);
                        if (owner != null) Notify.to(tx, owner, "sink-shop-closed", s[2]);
                        else pl.getLogger().warning("Tienda cerrada por propietario inválido: " + s[0]);
                    }
                }
            }
            if (compFee.signum() > 0) {
                for (String[] c : Sql.list(tx, "SELECT id,name,currency,ceo FROM companies WHERE kind='PLAYER' AND active=1", rs -> new String[]{rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)})) {
                    Tx.Mark mark = tx.savepoint("sinkcomp");
                    try {
                        BigDecimal fee = Money.scale(c[2], compFee);
                        if (fee.signum() <= 0) { tx.release(mark); continue; }
                        boolean charged = Ledger.transferOnce(tx, Acct.company(c[0]), dest, c[2], fee,
                                "SINK_COMPANY_UPKEEP", c[1], "sink-company:" + intervalMin + ":" + periodKey + ":" + c[0]);
                        if (charged) CompanyService.recordOperatingExpense(tx, c[0], fee);
                        tx.release(mark);
                    } catch (RuntimeException ex) {
                        tx.rollbackTo(mark);
                        if (c[3] != null && !c[3].isEmpty()) {
                            try { Notify.to(tx, UUID.fromString(c[3]), "sink-company-unpaid", c[1]); }
                            catch (IllegalArgumentException invalidCeo) {
                                pl.getLogger().warning("Empresa con CEO inválido durante cobro de mantenimiento: " + c[0]);
                            }
                        }
                    }
                }
            }
            if (decayPct.signum() > 0) {
                String cursorOwner = Sql.one(tx, "SELECT value FROM meta WHERE " + tx.dialect().quoteIdentifier("key")
                        + "='sinks.inactivity.cursor.owner'", rs -> rs.getString(1));
                String cursorCurrency = Sql.one(tx, "SELECT value FROM meta WHERE " + tx.dialect().quoteIdentifier("key")
                        + "='sinks.inactivity.cursor.currency'", rs -> rs.getString(1));
                cursorOwner = cursorOwner == null ? "" : cursorOwner;
                cursorCurrency = cursorCurrency == null ? "" : cursorCurrency;

                List<String[]> rows = Sql.list(tx,
                        "SELECT b.owner_id,b.currency,b.amount FROM balances b "
                                + "JOIN players p ON p.uuid=b.owner_id "
                                + "WHERE b.owner_type='PLAYER' AND p.last_seen<? "
                                + "AND (p.uuid>? OR (p.uuid=? AND b.currency>?)) "
                                + "ORDER BY p.uuid ASC,b.currency ASC LIMIT ?",
                        rs -> new String[]{rs.getString(1), rs.getString(2), rs.getString(3)},
                        cutoff, cursorOwner, cursorOwner, cursorCurrency, batchSize);

                if (rows.isEmpty() && !cursorOwner.isEmpty()) {
                    cursorOwner = "";
                    cursorCurrency = "";
                    rows = Sql.list(tx,
                            "SELECT b.owner_id,b.currency,b.amount FROM balances b "
                                    + "JOIN players p ON p.uuid=b.owner_id "
                                    + "WHERE b.owner_type='PLAYER' AND p.last_seen<? "
                                    + "AND (p.uuid>? OR (p.uuid=? AND b.currency>?)) "
                                    + "ORDER BY p.uuid ASC,b.currency ASC LIMIT ?",
                            rs -> new String[]{rs.getString(1), rs.getString(2), rs.getString(3)},
                            cutoff, cursorOwner, cursorOwner, cursorCurrency, batchSize);
                }

                if (!rows.isEmpty()) {
                    String[] last = rows.get(rows.size() - 1);
                    Sql.execUpsert(tx, "INSERT INTO meta(" + tx.dialect().quoteIdentifier("key") + ",value) VALUES(?,?)", "key", new String[]{"value"}, "sinks.inactivity.cursor.owner", last[0]);
                    Sql.execUpsert(tx, "INSERT INTO meta(" + tx.dialect().quoteIdentifier("key") + ",value) VALUES(?,?)", "key", new String[]{"value"}, "sinks.inactivity.cursor.currency", last[1]);

                    for (String[] r : rows) {
                        Tx.Mark mark = tx.savepoint("sinkdecay");
                        try {
                            UUID playerId = UUID.fromString(r[0]);
                            if (onlinePlayers.contains(playerId.toString())) { tx.release(mark); continue; }
                            BigDecimal bal = new BigDecimal(r[2]);
                            BigDecimal base = bal.subtract(exempt);
                            if (base.signum() <= 0) { tx.release(mark); continue; }
                            BigDecimal decay = Money.scale(r[1], base.multiply(decayPct)
                                    .divide(BigDecimal.valueOf(100), 8, RoundingMode.DOWN));
                            if (decay.signum() <= 0) { tx.release(mark); continue; }
                            Ledger.transferOnce(tx, Acct.player(r[0]), dest, r[1], decay,
                                    "SINK_INACTIVITY", "inactividad",
                                    "sink-decay:" + intervalMin + ":" + periodKey + ":" + r[0] + ":" + r[1]);
                            tx.release(mark);
                        } catch (RuntimeException ex) {
                            tx.rollbackTo(mark);
                            pl.getLogger().warning("Se omitió una cuenta de inactividad inválida: "
                                    + r[0] + "/" + r[1] + " (" + ex.getClass().getSimpleName() + ")");
                        }
                    }
                } else {
                    Sql.execUpsert(tx, "INSERT INTO meta(" + tx.dialect().quoteIdentifier("key") + ",value) VALUES(?,?)", "key", new String[]{"value"}, "sinks.inactivity.cursor.owner", "");
                    Sql.execUpsert(tx, "INSERT INTO meta(" + tx.dialect().quoteIdentifier("key") + ",value) VALUES(?,?)", "key", new String[]{"value"}, "sinks.inactivity.cursor.currency", "");
                }
            }
            OperationStore.complete(tx, periodOperationId, "completed");
            return null;
            }
        });
    }

    @Override
    public void open(Player p, Runnable back) {
        new ButtonMenu(pl, p, "&c&lSumideros de dinero", 4, true, () -> {
            List<Btn> l = new ArrayList<>();
            int slot = 10;
            for (SinkSettings.Def d : SinkSettings.DEFS.values()) {
                Material m = Material.matchMaterial(d.icon());
                l.add(new Btn(slot, Items.of(m == null ? Material.PAPER : m, "&e" + d.name(), "&7Valor: &f" + set.get(d.key()), "&8" + d.help(), "", "&eClic para cambiar"),
                        c -> Prompt.ask(p, d.name() + ": escribe el nuevo valor", s -> {
                            if (d.key().equals("destination")) {
                                String v = s.trim().toUpperCase();
                                if (!v.equals("BURN") && !v.equals("TREASURY")) { Msg.send(p, "invalid-number"); open(p, back); return; }
                                set.set(d.key(), v).whenComplete((r, t) -> Tasks.sync(() -> open(p, back)));
                            } else {
                                BigDecimal v = Money.parse(s);
                                if (v == null || v.signum() < 0) { Msg.send(p, "invalid-number"); open(p, back); return; }
                                set.set(d.key(), v.toPlainString()).whenComplete((r, t) -> Tasks.sync(() -> open(p, back)));
                            }
                        }, () -> open(p, back))));
                slot += slot == 12 ? 2 : 1;
                if (slot == 17) slot = 19;
            }
            return l;
        }).back(back).open();
    }
}
