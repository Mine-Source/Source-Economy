package com.minesource.economy.admin;

import com.minesource.economy.core.Cmds;
import com.minesource.economy.core.Currency;
import com.minesource.economy.core.SourceEconomyPlugin;
import com.minesource.economy.core.Ledger;
import com.minesource.economy.core.Mailbox;
import com.minesource.economy.core.Inv;
import com.minesource.economy.core.Module;
import com.minesource.economy.core.Money;
import com.minesource.economy.core.Msg;
import com.minesource.economy.core.Tasks;
import com.minesource.economy.eco.EconomyModule;
import com.minesource.economy.gui.Btn;
import com.minesource.economy.gui.ButtonMenu;
import com.minesource.economy.gui.Items;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.bukkit.Material;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

/** /eco: the central menu that links every module. */
public final class AdminHub {
    private static final int[] SLOTS = {10, 11, 12, 13, 14, 15, 16, 19, 20, 21, 22, 23, 24, 25, 28, 29, 30, 31, 32, 33, 34};
    private final SourceEconomyPlugin pl;

    public AdminHub(SourceEconomyPlugin pl) { this.pl = pl; }

    public void registerCommand() {
        Cmds.register(pl, "eco", "sourceeconomy.use", false, this::command, (s, a) -> {
            if (a.length == 1) {
                List<String> o = new ArrayList<>();
                if (s.hasPermission("sourceeconomy.admin")) {
                    o.addAll(Arrays.asList("give", "take", "set", "currency", "menus", "reload"));
                    if (pl.db().supportsFileBackup()) o.addAll(Arrays.asList("backup", "restore"));
                }
                if (s.hasPermission("sourceeconomy.mailbox.admin")) o.add("quarantine");
                if (s instanceof Player) o.addAll(List.of("menu", "open"));
                return Cmds.filter(o, a[0]);
            }
            if (a.length == 2 && a[0].equalsIgnoreCase("restore") && s.hasPermission("sourceeconomy.admin") && pl.db().supportsFileBackup()) {
                java.io.File dir = pl.db().backupDir();
                java.io.File[] backups = dir.listFiles((d, name) -> name.endsWith(".db") && !name.contains(".."));
                List<String> names = new ArrayList<>();
                if (backups != null) for (java.io.File backup : backups) names.add(backup.getName());
                return Cmds.filter(names, a[1]);
            }
            if (a.length == 2 && a[0].equalsIgnoreCase("open") && s instanceof Player) {
                return Cmds.filter(pl.modules().values().stream().filter(m -> s.hasPermission(m.permission())).map(Module::id).toList(), a[1]);
            }
            if (a.length == 2 && a[0].equalsIgnoreCase("menu") && s instanceof Player) {
                return Cmds.filter(new ArrayList<>(com.minesource.economy.gui.MenuCfg.customIds()), a[1]);
            }
            if (a[0].equalsIgnoreCase("quarantine") && s.hasPermission("sourceeconomy.mailbox.admin")) {
                if (a.length == 2) return Cmds.filter(Arrays.asList("list", "inspect", "release", "replace", "retry", "claims", "reconcile", "itemops"), a[1]);
                if (a.length == 3 && (a[1].equalsIgnoreCase("retry") || a[1].equalsIgnoreCase("claims")
                        || a[1].equalsIgnoreCase("reconcile") || a[1].equalsIgnoreCase("itemops"))) return Cmds.players(a[2]);
                return List.of();
            }
            if (!s.hasPermission("sourceeconomy.admin")) return List.of();
            boolean bal = a[0].equals("give") || a[0].equals("take") || a[0].equals("set");
            if (a.length == 2 && bal) return Cmds.players(a[1]);
            if (bal && (a.length == 3 || a.length == 4)) {
                List<String> o = currencyIds();
                if (a.length == 3) o.addAll(List.of("100", "1000", "1k", "1m"));
                return Cmds.filter(o, a[a.length - 1]);
            }
            if (a[0].equals("currency")) {
                if (a.length == 2) return Cmds.filter(Arrays.asList("list", "default", "delete"), a[1]);
                if (a.length == 3 && !a[1].equals("list")) return Cmds.filter(currencyIds(), a[2]);
                if (a.length >= 4 && a[1].equals("delete")) return Cmds.filter(Arrays.asList("convert", "confirm"), a[a.length - 1]);
            }
            if (a[0].equals("menus") && a.length == 2) return Cmds.filter(Arrays.asList("list", "reload"), a[1]);
            if (a[0].equals("menu") && a.length == 2) return Cmds.filter(new ArrayList<>(com.minesource.economy.gui.MenuCfg.customIds()), a[1]);
            return null;
        });
    }

    private void command(CommandSender s, String[] a) {
        if (a.length == 0) {
            if (!(s instanceof Player p)) { Msg.send(s, "players-only"); return; }
            open(p);
            return;
        }
        String sub = a[0].toLowerCase();
        if (sub.equals("menu") && a.length > 1 && s instanceof Player p) {
            if (!com.minesource.economy.gui.CustomMenu.open(pl, p, a[1], () -> open(p))) Msg.send(s, "menu-not-found", a[1]);
            return;
        }
        if (sub.equals("open") && a.length > 1 && s instanceof Player p) {
            Module m = pl.module(a[1].toLowerCase());
            if (m == null) { Msg.send(s, "module-disabled"); return; }
            if (!p.hasPermission(m.permission())) { Msg.send(p, "no-permission"); return; }
            m.open(p, () -> open(p));
            return;
        }
        if (sub.equals("quarantine")) {
            if (!s.hasPermission("sourceeconomy.mailbox.admin")) { Msg.send(s, "no-permission"); return; }
            quarantineCmd(s, a);
            return;
        }
        if (!s.hasPermission("sourceeconomy.admin")) { Msg.send(s, "no-permission"); return; }
        switch (sub) {
            case "reload" -> { pl.reloadAll(); Msg.send(s, "reloaded"); }
            case "backup" -> {
                if (!pl.db().supportsFileBackup()) { Msg.send(s, "backup-remote-unsupported"); return true; }
                pl.db().backup("economy-manual").whenComplete((f, t) -> Tasks.sync(() -> {
                    if (t != null) Msg.send(s, "backup-failed"); else Msg.send(s, "backup-done", f.getName());
                }));
            }
            case "restore" -> {
                if (!pl.db().supportsFileBackup()) { Msg.send(s, "backup-remote-unsupported"); return; }
                restore(s, a);
            }
            case "give", "take", "set" -> balanceOp(s, sub, a);
            case "currency", "moneda" -> currencyCmd(s, a);
            case "menus" -> menusCmd(s, a);
            default -> Msg.send(s, "usage-eco");
        }
    }


    private void quarantineCmd(CommandSender sender, String[] args) {
        if ((args.length == 2 || args.length == 3) && args[1].equalsIgnoreCase("list")) {
            int page = 1;
            if (args.length == 3) {
                try { page = Integer.parseInt(args[2]); }
                catch (NumberFormatException invalid) { Msg.send(sender, "invalid-amount"); return; }
            }
            if (page < 1 || page > 40_001) { Msg.send(sender, "invalid-amount"); return; }
            final int selectedPage = page;
            Mailbox.quarantineList(25, (page - 1) * 25).whenComplete((rows, error) -> Tasks.sync(() -> {
                if (error != null) { Msg.error(sender, error); return; }
                if (rows == null || rows.isEmpty()) { Msg.send(sender, "mailbox-quarantine-empty"); return; }
                Msg.send(sender, "mailbox-quarantine-header", selectedPage, rows.size());
                for (Mailbox.QuarantineInfo row : rows) {
                    Msg.send(sender, "mailbox-quarantine-line", row.id(), row.owner(), row.amount(), row.source(), row.reason());
                }
                if (rows.size() == 25) Msg.send(sender, "mailbox-quarantine-more", selectedPage + 1);
            }));
            return;
        }
        if (args.length == 3 && args[1].equalsIgnoreCase("itemops")) {
            Player target = org.bukkit.Bukkit.getPlayerExact(args[2]);
            if (target == null) { Msg.send(sender, "mailbox-recovery-retry-offline"); return; }
            List<String> operations = Mailbox.quarantinedItemOperations(target.getUniqueId());
            if (operations.isEmpty()) {
                Msg.send(sender, "mailbox-recovery-itemops-empty", target.getName());
                return;
            }
            Msg.send(sender, "mailbox-recovery-itemops-header", target.getName(), operations.size());
            for (String operationId : operations) Msg.send(sender, "mailbox-recovery-itemops-line", operationId);
            Msg.send(sender, "mailbox-recovery-itemops-help");
            return;
        }
        if (args.length == 3 && args[1].equalsIgnoreCase("claims")) {
            Player target = org.bukkit.Bukkit.getPlayerExact(args[2]);
            if (target == null) { Msg.send(sender, "mailbox-recovery-retry-offline"); return; }
            Mailbox.recoveryClaims(target).whenComplete((claims, error) -> Tasks.sync(() -> {
                if (error != null) { Msg.error(sender, error); return; }
                if (claims == null || claims.isEmpty()) {
                    Msg.send(sender, "mailbox-recovery-claims-empty", target.getName());
                    return;
                }
                Msg.send(sender, "mailbox-recovery-claims-header", target.getName(), claims.size());
                for (Mailbox.RecoveryClaimInfo claim : claims) {
                    Msg.send(sender, "mailbox-recovery-claim-line", claim.rowId(), claim.source(),
                            claim.pendingAmount(), claim.claimAmount(), claim.baseline(), claim.present(),
                            claim.present() - claim.baseline());
                }
                Msg.send(sender, "mailbox-recovery-claims-warning");
            }));
            return;
        }
        if (args.length == 5 && args[1].equalsIgnoreCase("reconcile")) {
            Player target = org.bukkit.Bukkit.getPlayerExact(args[2]);
            if (target == null) { Msg.send(sender, "mailbox-recovery-retry-offline"); return; }
            final long rowId;
            final int delivered;
            try {
                rowId = Long.parseLong(args[3]);
                delivered = Integer.parseInt(args[4]);
            } catch (NumberFormatException invalid) { Msg.send(sender, "invalid-amount"); return; }
            if (rowId <= 0 || delivered < 0 || delivered > 1_000_000) {
                Msg.send(sender, "invalid-amount");
                return;
            }
            Mailbox.reconcileClaim(target, rowId, delivered, sender.getName())
                    .whenComplete((resolved, error) -> Tasks.sync(() -> {
                        if (error != null) Msg.error(sender, error);
                        else if (!Boolean.TRUE.equals(resolved)) Msg.send(sender, "mailbox-quarantine-missing", rowId);
                        else Msg.send(sender, "mailbox-recovery-claim-reconciled", rowId, delivered, target.getName());
                    }));
            return;
        }
        if (args.length == 3 && args[1].equalsIgnoreCase("retry")) {
            Player target = org.bukkit.Bukkit.getPlayerExact(args[2]);
            if (target == null) { Msg.send(sender, "mailbox-recovery-retry-offline"); return; }
            Mailbox.retryRecovery(target.getUniqueId(), sender.getName()).whenComplete((retried, error) -> Tasks.sync(() -> {
                if (error != null) Msg.error(sender, error);
                else if (!Boolean.TRUE.equals(retried)) Msg.send(sender, "mailbox-recovery-retry-offline");
                else Msg.send(sender, "mailbox-recovery-retry-done", target.getName());
            }));
            return;
        }
        if (args.length == 4 && args[1].equalsIgnoreCase("replace")) {
            if (!(sender instanceof Player player)) { Msg.send(sender, "players-only"); return; }
            final long id;
            final int amount;
            try {
                id = Long.parseLong(args[2]);
                amount = Integer.parseInt(args[3]);
            } catch (NumberFormatException invalid) { Msg.send(sender, "invalid-amount"); return; }
            if (id <= 0 || amount <= 0 || amount > 1_000_000) { Msg.send(sender, "invalid-amount"); return; }
            var template = Inv.hand(player);
            if (template == null) { Msg.send(sender, "hold-item"); return; }
            final String replacementType = template.getType().name();
            final com.minesource.economy.core.ItemOperation reservation;
            try { reservation = Mailbox.prepareRemoval(player, template, amount, "mailbox-quarantine-replacement"); }
            catch (RuntimeException | LinkageError failure) { Msg.error(sender, failure); return; }
            Mailbox.replaceQuarantine(id, reservation, player.getUniqueId(), sender.getName(), replacementType)
                    .whenComplete((replaced, error) -> Tasks.sync(() -> {
                        if (error != null) { Msg.error(sender, error); return; }
                        if (!Boolean.TRUE.equals(replaced)) Msg.send(sender, "mailbox-quarantine-missing", id);
                        else Msg.send(sender, "mailbox-quarantine-replaced", id, amount);
                    }));
            return;
        }
        if ((args.length == 3) && (args[1].equalsIgnoreCase("inspect") || args[1].equalsIgnoreCase("release"))) {
            final long id;
            try { id = Long.parseLong(args[2]); }
            catch (NumberFormatException invalid) { Msg.send(sender, "invalid-amount"); return; }
            if (id <= 0) { Msg.send(sender, "invalid-amount"); return; }
            if (args[1].equalsIgnoreCase("inspect")) {
                Mailbox.quarantineInfo(id).whenComplete((row, error) -> Tasks.sync(() -> {
                    if (error != null) { Msg.error(sender, error); return; }
                    if (row == null) { Msg.send(sender, "mailbox-quarantine-missing", id); return; }
                    Msg.send(sender, "mailbox-quarantine-inspect", row.id(), row.status(), row.owner(), row.amount(),
                            row.source(), row.reason(), java.time.Instant.ofEpochMilli(row.detectedAt()).toString(), row.payloadHash());
                }));
            } else {
                Mailbox.releaseQuarantine(id, sender.getName()).whenComplete((released, error) -> Tasks.sync(() -> {
                    if (error != null) { Msg.error(sender, error); return; }
                    if (!Boolean.TRUE.equals(released)) Msg.send(sender, "mailbox-quarantine-missing", id);
                    else Msg.send(sender, "mailbox-quarantine-released", id);
                }));
            }
            return;
        }
        Msg.send(sender, "usage-eco-quarantine");
    }

    /**
     * Restores a verified snapshot by restarting this plugin against the selected database.
     * Console-only and refuses while players are online to prevent active sessions being rolled back.
     */
    private void restore(CommandSender sender, String[] args) {
        if (!pl.db().supportsFileBackup()) { Msg.send(sender, "backup-remote-unsupported"); return; }
        if (sender instanceof Player) { Msg.send(sender, "restore-console-only"); return; }
        if (args.length != 2) { Msg.send(sender, "usage-eco"); return; }
        if (!org.bukkit.Bukkit.getOnlinePlayers().isEmpty()) { Msg.send(sender, "restore-players-online"); return; }

        final java.io.File backup;
        try {
            java.io.File directory = pl.db().backupDir().getCanonicalFile();
            backup = new java.io.File(directory, args[1]).getCanonicalFile();
            if (!backup.isFile() || !backup.getName().endsWith(".db") || !directory.equals(backup.getParentFile())) {
                Msg.send(sender, "restore-invalid-backup");
                return;
            }
        } catch (Exception invalid) {
            Msg.send(sender, "restore-invalid-backup");
            return;
        }

        Msg.send(sender, "restore-started", backup.getName());
        com.minesource.economy.core.Db previousDb = pl.db();
        previousDb.backupPreservingHistory("pre-restore").whenComplete((safety, backupError) -> Tasks.sync(() -> {
            if (backupError != null || safety == null) {
                Msg.send(sender, "backup-failed");
                return;
            }
            org.bukkit.plugin.PluginManager manager = org.bukkit.Bukkit.getPluginManager();
            boolean shutdownBackup = pl.getConfig().getBoolean("database.backup.on-shutdown", false);
            try {
                // The pre-restore snapshot is already secured; avoid a second rotation pass deleting
                // the selected restore source while the plugin is being disabled.
                pl.getConfig().set("database.backup.on-shutdown", false);
                manager.disablePlugin(pl);
                previousDb.installBackup(backup);
                manager.enablePlugin(pl);
                if (pl.isEnabled()) {
                    Msg.send(sender, "restore-success", backup.getName());
                    return;
                }
                pl.getLogger().severe("Restore target failed to initialize; attempting automatic rollback from " + safety.getName());
            } catch (Exception restoreError) {
                if (pl.isEnabled()) pl.getConfig().set("database.backup.on-shutdown", shutdownBackup);
                pl.getLogger().log(java.util.logging.Level.SEVERE, "Database restore failed; attempting automatic rollback from " + safety.getName(), restoreError);
            }

            if (pl.isEnabled()) {
                Msg.send(sender, "restore-failed");
                return;
            }

            try {
                previousDb.installBackup(safety);
                if (!pl.isEnabled()) manager.enablePlugin(pl);
                if (pl.isEnabled()) Msg.send(sender, "restore-rollback-success", safety.getName());
                else Msg.send(sender, "restore-rollback-failed");
            } catch (Exception rollbackError) {
                pl.getLogger().log(java.util.logging.Level.SEVERE, "Automatic database rollback failed. Keep " + safety.getAbsolutePath() + " for manual recovery.", rollbackError);
                Msg.send(sender, "restore-rollback-failed");
            }
        }));
    }

    /** The currency ids, for messages and tab completion. */
    private String currencyList() {
        StringBuilder sb = new StringBuilder();
        for (Currency c : pl.currencies().all()) sb.append(c.id()).append(c.isDefault() ? "*" : "").append(", ");
        return sb.length() > 2 ? sb.substring(0, sb.length() - 2) : "-";
    }

    private List<String> currencyIds() {
        List<String> ids = new ArrayList<>();
        for (Currency c : pl.currencies().all()) ids.add(c.id());
        return ids;
    }

    /**
     * /eco give|take|set <player> <amount> [currency]  (the amount and the currency may come in either order).
     * With several currencies the currency is mandatory: no silent default, no guessing.
     */
    private void balanceOp(CommandSender s, String sub, String[] a) {
        if (a.length < 3) { Msg.send(s, "usage-eco"); return; }
        String target = a[1];
        BigDecimal amt = null;
        Currency c = null;
        for (int i = 2; i < a.length && i < 4; i++) {
            Currency maybe = pl.currencies().get(a[i]);
            if (maybe != null && c == null) { c = maybe; continue; }
            BigDecimal v = Money.parse(a[i]);
            if (v != null && amt == null) { amt = v; continue; }
            Msg.send(s, maybe == null && v == null && i == 3 ? "unknown-currency" : "invalid-amount", a[i]);
            return;
        }
        if (amt == null) { Msg.send(s, "invalid-amount"); return; }
        if (c == null) {
            if (pl.currencies().all().size() > 1) { Msg.send(s, "currency-required", currencyList()); return; }
            c = pl.currencies().def();
        }
        if (amt.signum() < 0) { Msg.send(s, "invalid-amount"); return; }
        final Currency cur = c;
        final BigDecimal fAmt = amt;
        EconomyModule em = (EconomyModule) pl.module("economy");
        em.service().admin(s.getName(), sub, target, cur.id(), fAmt).whenComplete((r, t) -> Tasks.sync(() -> {
            if (t != null) { Msg.error(s, t); return; }
            Msg.send(s, "admin-" + sub + "-done", target, Money.fmt(cur.id(), fAmt), cur.name(), Money.fmt(cur.id(), r));
            Player tp = org.bukkit.Bukkit.getPlayerExact(target);
            if (tp != null && !tp.equals(s) && pl.getConfig().getBoolean("economy.notify-admin-changes", true)) {
                Msg.send(tp, "admin-" + sub + "-notify", Money.fmt(cur.id(), fAmt), cur.name(), Money.fmt(cur.id(), r));
            }
        }));
    }

    /** /eco currency list | default <id> | delete <id> [convert <rate>] [confirm] */
    private void currencyCmd(CommandSender s, String[] a) {
        String op = a.length > 1 ? a[1].toLowerCase() : "list";
        switch (op) {
            case "list" -> {
                Msg.send(s, "currency-list-header");
                for (Currency c : pl.currencies().all()) s.sendMessage(Msg.raw("currency-list-line", c.id(), c.name(), c.symbol(), c.decimals(), c.isDefault() ? Msg.raw("currency-default-tag") : ""));
            }
            case "default" -> {
                Currency c = a.length > 2 ? pl.currencies().get(a[2]) : null;
                if (c == null) { Msg.send(s, "unknown-currency", a.length > 2 ? a[2] : "?"); return; }
                pl.currencies().save(new Currency(c.id(), c.name(), c.symbol(), c.decimals(), c.startBalance(), c.transferable(), true, c.color()), s.getName())
                        .whenComplete((r, t) -> Tasks.sync(() -> { if (t != null) Msg.error(s, t); else Msg.send(s, "currency-now-default", c.name()); }));
            }
            case "delete" -> {
                if (a.length < 3) { Msg.send(s, "usage-eco-currency"); return; }
                Currency c = pl.currencies().get(a[2]);
                if (c == null) { Msg.send(s, "unknown-currency", a[2]); return; }
                BigDecimal rate = BigDecimal.ZERO;
                boolean confirm = false;
                for (int i = 3; i < a.length; i++) {
                    if (a[i].equalsIgnoreCase("confirm") || a[i].equalsIgnoreCase("confirmar")) confirm = true;
                    else if ((a[i].equalsIgnoreCase("convert") || a[i].equalsIgnoreCase("convertir")) && i + 1 < a.length) {
                        rate = Money.parse(a[++i]);
                        if (rate == null || rate.signum() <= 0) { Msg.send(s, "invalid-amount"); return; }
                    } else { Msg.send(s, "usage-eco-currency"); return; }
                }
                final BigDecimal fRate = rate;
                final boolean fConfirm = confirm;
                final String def = pl.currencies().defId();
                pl.currencies().impact(c.id()).whenComplete((im, t) -> Tasks.sync(() -> {
                    if (t != null) { Msg.error(s, t); return; }
                    if (c.isDefault()) { Msg.send(s, "currency-default-delete"); return; }
                    if (im.blocked()) { Msg.send(s, "currency-has-live", im.liveAuctions(), im.liveOrders()); return; }
                    if (!fConfirm) {
                        Msg.send(s, "currency-delete-preview", c.name(), im.holders(), im.total().toPlainString(), im.configRows(), def,
                                fRate.signum() == 0 ? Msg.raw("currency-delete-discard") : Msg.raw("currency-delete-convert", fRate.toPlainString()));
                        Msg.send(s, "currency-delete-confirm", c.id() + (fRate.signum() > 0 ? " convert " + fRate.toPlainString() : ""));
                        return;
                    }
                    pl.currencies().delete(c.id(), s.getName(), def, fRate).whenComplete((r, t2) -> Tasks.sync(() -> {
                        if (t2 != null) Msg.error(s, t2); else Msg.send(s, "currency-deleted", c.name());
                    }));
                }));
            }
            default -> Msg.send(s, "usage-eco-currency");
        }
    }

    private void menusCmd(CommandSender s, String[] a) {
        String op = a.length > 1 ? a[1].toLowerCase() : "list";
        if (op.equals("reload")) { com.minesource.economy.gui.MenuCfg.load(pl); Msg.send(s, "menus-reloaded"); return; }
        if (op.equals("list")) {
            Msg.send(s, "menus-list-header");
            for (String id : com.minesource.economy.gui.MenuCfg.knownIds()) s.sendMessage(Msg.color("&8- &f" + id));
            return;
        }
        Msg.send(s, "usage-eco-menus");
    }

    public void open(Player p) {
        boolean admin = p.hasPermission("sourceeconomy.admin");
        new ButtonMenu(pl, p, com.minesource.economy.gui.Theme.gradient("Source-Economy", "FFB020", "FF6B6B", true) + (admin ? " &8- &cAdministración" : ""), 5, true, () -> {
            List<Btn> l = new ArrayList<>();
            int i = 0;
            for (Module m : pl.modules().values()) {
                if (i >= SLOTS.length) break;
                if (!p.hasPermission(m.permission())) continue;
                l.add(Btn.of(SLOTS[i++], Items.of(m.icon(), m.title(), "&7" + m.description(), "", "&e▸ Clic para abrir"), () -> m.open(p, () -> open(p))));
            }
            String dc = pl.currencies().defId();
            l.add(Btn.of(4, Items.head(p, "&6&l" + p.getName(), "&7Saldo: &a" + Money.plain(dc, Ledger.cached(p.getUniqueId(), dc)), "", admin ? "&aModo administrador" : "&7Modo jugador"), () -> {}));
            l.add(Btn.of(40, Items.of(Material.BOOK, "&7Source-Economy v" + pl.getDescription().getVersion(), "&7Módulos activos: &f" + pl.modules().size(), admin ? "&aModo administrador" : "&7Modo jugador"), () -> {}));
            return l;
        }).open();
    }
}
