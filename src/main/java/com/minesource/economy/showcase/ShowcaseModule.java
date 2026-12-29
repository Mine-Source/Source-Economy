package com.minesource.economy.showcase;

import com.minesource.economy.ah.AuctionModule;
import com.minesource.economy.core.Cmds;
import com.minesource.economy.core.EcoException;
import com.minesource.economy.core.Module;
import com.minesource.economy.core.OutboxStore;
import com.minesource.economy.core.Msg;
import com.minesource.economy.core.Tasks;
import com.minesource.economy.market.MarketHub;
import com.minesource.economy.showcase.ShowcaseService.Cand;
import com.minesource.economy.showcase.ShowcaseService.Showcase;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Interaction;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.persistence.PersistentDataType;

/** Showcases: floating items above a block that rotate through auctions or shop products. */
public final class ShowcaseModule extends Module implements Listener {
    private ShowcaseService svc;
    private ShowcaseManager mgr;
    private ShowcaseMenus menus;
    private final Map<UUID, Long> cooldown = new ConcurrentHashMap<>();

    @Override public String id() { return "showcase"; }
    @Override public String title() { return "&bVitrinas"; }
    @Override public String icon() { return "ITEM_FRAME"; }
    @Override public String description() { return "Objetos flotantes con subastas y tienda rotativas"; }
    @Override public String permission() { return "sourceeconomy.showcase.admin"; }

    @Override
    public void enable() {
        svc = new ShowcaseService(pl);
        mgr = new ShowcaseManager(pl, svc);
        menus = new ShowcaseMenus(pl, svc, mgr, this);
        pl.getServer().getPluginManager().registerEvents(this, pl);
        pl.track(Tasks.timer(40L, 20L, mgr::tick));
        pl.track(Tasks.timer(200L, 200L, mgr::validate));
        mgr.reload();
        Cmds.register(pl, "showcase", "sourceeconomy.showcase.admin", false, this::command, (s, a) -> {
            if (a.length == 1) return Cmds.filter(Arrays.asList("create", "remove", "list", "tp", "refresh", "set", "reload"), a[0]);
            if (a.length == 2 && a[0].equalsIgnoreCase("create")) return Cmds.filter(Arrays.asList("auction", "shop"), a[1]);
            if (a.length == 3 && a[0].equalsIgnoreCase("set")) return Cmds.filter(Arrays.asList("name", "source", "market", "items", "category", "type", "rotate", "label", "enabled"), a[2]);
            return null;
        });
    }

    @Override
    public void disable() { if (mgr != null) mgr.shutdown(); }

    @Override
    public void open(Player p, Runnable back) { menus.list(p, back); }

    @Override
    public CompletableFuture<Void> onClusterEvent(OutboxStore.Event event) {
        return mgr != null && "SHOWCASE_RELOAD".equals(event.eventType())
                ? mgr.reloadAsync() : CompletableFuture.completedFuture(null);
    }

    @Override
    public CompletableFuture<Void> onClusterReconnect() {
        return mgr == null ? CompletableFuture.completedFuture(null) : mgr.reloadAsync();
    }

    // ------------------------------------------------------------------ commands

    private void command(CommandSender s, String[] a) {
        if (a.length == 0) {
            if (s instanceof Player p) menus.list(p, p::closeInventory); else Msg.send(s, "usage-showcase");
            return;
        }
        switch (a[0].toLowerCase(Locale.ROOT)) {
            case "create" -> create(s, a);
            case "remove", "delete" -> remove(s, a);
            case "list" -> svc.all().whenComplete((l, t) -> Tasks.sync(() -> {
                if (t != null) { Msg.error(s, t); return; }
                Msg.send(s, "showcase-list-header", l.size());
                for (Showcase sc : l) s.sendMessage(Msg.raw("showcase-list-line", sc.id(), sc.name(), sc.source(), sc.world(), sc.x() + "," + sc.y() + "," + sc.z(), sc.rotateSec(), sc.enabled() ? "&aon" : "&coff"));
            }));
            case "tp" -> tp(s, a);
            case "refresh" -> {
                if (a.length > 1) {
                    svc.find(a[1]).whenComplete((sc, t) -> Tasks.sync(() -> {
                        if (t != null) { Msg.error(s, t); return; }
                        if (sc == null) { Msg.send(s, "showcase-not-found", a[1]); return; }
                        mgr.forceRotate(sc.id());
                        Msg.send(s, "showcase-refreshed");
                    }));
                } else {
                    svc.all().thenAccept(l -> Tasks.sync(() -> { l.forEach(x -> mgr.forceRotate(x.id())); Msg.send(s, "showcase-refreshed"); }));
                }
            }
            case "reload" -> { mgr.reload(); Msg.send(s, "showcase-refreshed"); }
            case "set" -> set(s, a);
            default -> Msg.send(s, "usage-showcase");
        }
    }

    private static Integer toInt(String s) {
        try { return Integer.parseInt(s.trim()); } catch (NumberFormatException e) { return null; }
    }

    private void create(CommandSender s, String[] a) {
        if (!(s instanceof Player p)) { Msg.send(s, "players-only"); return; }
        if (a.length < 2) { Msg.send(s, "usage-showcase"); return; }
        String src = switch (a[1].toLowerCase(Locale.ROOT)) {
            case "auction", "subasta", "subastas", "ah" -> ShowcaseService.AUCTION;
            case "shop", "tienda", "market", "mercado" -> ShowcaseService.SHOP;
            default -> null;
        };
        if (src == null) { Msg.send(s, "usage-showcase"); return; }
        String market = null;
        int rot = 60;
        for (int i = 2; i < a.length; i++) {
            Integer n = toInt(a[i]);
            if (n != null) rot = n;
            else if (src.equals(ShowcaseService.SHOP) && market == null && !a[i].equals("-")) market = a[i].toLowerCase(Locale.ROOT);
        }
        createAtLook(p, src, market, rot);
    }

    /** Creates a showcase above the block the player is looking at. Used by the command and the admin GUI. */
    void createAtLook(Player p, String src, String market, int rot) {
        Block b = p.getTargetBlockExact(6);
        if (b == null || b.getType().isAir() || b.isLiquid()) { Msg.send(p, "showcase-look-block"); return; }
        if (!b.getRelative(0, 1, 0).isPassable() || !b.getRelative(0, 2, 0).isPassable()) { Msg.send(p, "showcase-no-space"); return; }
        final String world = b.getWorld().getName();
        final int x = b.getX(), y = b.getY(), z = b.getZ();
        if (src.equals(ShowcaseService.SHOP) && market == null) {
            if (pl.module("shop") == null && pl.module("markets") == null) { Msg.send(p, "module-disabled"); return; }
            MarketHub.of(pl).service.shop().whenComplete((m, t) -> Tasks.sync(() -> {
                if (t != null || m == null) { Msg.send(p, "market-not-found"); return; }
                insert(p, world, x, y, z, src, m.id(), rot);
            }));
            return;
        }
        insert(p, world, x, y, z, src, market, rot);
    }

    private void insert(Player p, String world, int x, int y, int z, String src, String market, int rot) {
        svc.create(p.getName(), world, x, y, z, src, market, rot).whenComplete((id, t) -> Tasks.sync(() -> {
            if (t != null) { Msg.error(p, t); return; }
            mgr.reload();
            Msg.send(p, "showcase-created", id, "vitrina-" + id);
        }));
    }

    private void remove(CommandSender s, String[] a) {
        if (a.length > 1) {
            svc.find(a[1]).whenComplete((sc, t) -> Tasks.sync(() -> {
                if (t != null) { Msg.error(s, t); return; }
                if (sc == null) { Msg.send(s, "showcase-not-found", a[1]); return; }
                delete(s, sc);
            }));
            return;
        }
        if (!(s instanceof Player p)) { Msg.send(s, "usage-showcase"); return; }
        svc.all().whenComplete((l, t) -> Tasks.sync(() -> {
            if (t != null) { Msg.error(s, t); return; }
            Showcase best = null;
            double bd = 36;
            for (Showcase sc : l) {
                if (!sc.world().equals(p.getWorld().getName())) continue;
                double d = p.getLocation().distanceSquared(new Location(p.getWorld(), sc.x() + 0.5, sc.y() + 1.5, sc.z() + 0.5));
                if (d < bd) { bd = d; best = sc; }
            }
            if (best == null) { Msg.send(s, "showcase-none-near"); return; }
            delete(s, best);
        }));
    }

    void delete(CommandSender s, Showcase sc) {
        svc.delete(s.getName(), sc.id()).whenComplete((r, t) -> Tasks.sync(() -> {
            if (t != null) { Msg.error(s, t); return; }
            mgr.remove(sc.id());
            Msg.send(s, "showcase-removed", sc.name());
        }));
    }

    private void tp(CommandSender s, String[] a) {
        if (!(s instanceof Player p)) { Msg.send(s, "players-only"); return; }
        if (a.length < 2) { Msg.send(s, "usage-showcase"); return; }
        svc.find(a[1]).whenComplete((sc, t) -> Tasks.sync(() -> {
            if (t != null) { Msg.error(s, t); return; }
            if (sc == null) { Msg.send(s, "showcase-not-found", a[1]); return; }
            teleport(p, sc);
        }));
    }

    void teleport(Player p, Showcase sc) {
        World w = Bukkit.getWorld(sc.world());
        if (w == null) { Msg.send(p, "showcase-world-missing", sc.world()); return; }
        p.teleport(new Location(w, sc.x() + 0.5, sc.y() + 1, sc.z() + 2.5, 180f, 0f));
    }

    private void set(CommandSender s, String[] a) {
        if (a.length < 4) { Msg.send(s, "usage-showcase"); return; }
        String field = a[2].toLowerCase(Locale.ROOT);
        String raw = String.join(" ", Arrays.copyOfRange(a, 3, a.length)).trim();
        boolean none = raw.equals("-") || raw.equalsIgnoreCase("all") || raw.equalsIgnoreCase("todo") || raw.equalsIgnoreCase("todos");
        String col;
        Object value;
        switch (field) {
            case "name", "nombre" -> { col = "name"; value = raw; }
            case "source", "tipo" -> {
                String r = raw.toLowerCase(Locale.ROOT);
                col = "source";
                value = r.startsWith("sh") || r.startsWith("t") || r.startsWith("m") ? "SHOP" : "AUCTION";
            }
            case "market", "mercado" -> { col = "market"; value = none ? null : raw.toLowerCase(Locale.ROOT); }
            case "items", "productos" -> { col = "product_ids"; value = none ? null : raw; }
            case "category", "categoria" -> { col = "category"; value = none ? null : raw.toLowerCase(Locale.ROOT); }
            case "type", "anuncio" -> { col = "auction_type"; value = raw; }
            case "rotate", "rotacion", "segundos" -> { col = "rotate_sec"; value = raw; }
            case "label", "etiqueta" -> { col = "label"; value = Arrays.asList("on", "true", "si", "yes", "1").contains(raw.toLowerCase(Locale.ROOT)); }
            case "enabled", "activa" -> { col = "enabled"; value = Arrays.asList("on", "true", "si", "yes", "1").contains(raw.toLowerCase(Locale.ROOT)); }
            default -> { Msg.send(s, "usage-showcase"); return; }
        }
        final String fCol = col;
        final Object fVal = value;
        svc.find(a[1]).thenCompose(sc -> {
            if (sc == null) throw new EcoException("showcase-not-found", a[1]);
            return svc.set(s.getName(), sc.id(), fCol, fVal);
        }).whenComplete((r, t) -> Tasks.sync(() -> {
            if (t != null) { Msg.error(s, t); return; }
            mgr.reload();
            Msg.send(s, "saved");
        }));
    }

    // ------------------------------------------------------------------ clicks on the world

    private void click(Player p, long id) {
        long now = System.currentTimeMillis();
        Long last = cooldown.put(p.getUniqueId(), now);
        if (last != null && now - last < 500) return;
        if (!p.hasPermission("sourceeconomy.use")) return;
        ShowcaseManager.State st = mgr.state(id);
        Cand c = st == null ? null : st.cand;
        if (c == null) { Msg.send(p, "showcase-empty"); return; }
        if (c.kind().equals(ShowcaseService.AUCTION)) {
            if (!(pl.module("auction") instanceof AuctionModule am) || am.menus() == null) { Msg.send(p, "module-disabled"); return; }
            am.menus().detail(p, c.id(), p::closeInventory);
            return;
        }
        MarketHub hub = MarketHub.of(pl);
        hub.service.market(c.market()).whenComplete((m, t) -> Tasks.sync(() -> {
            if (t != null || m == null) { Msg.send(p, "market-not-found"); return; }
            if (!hub.menus.canAccess(p, m)) { Msg.send(p, "no-permission"); return; }
            hub.menus.productMenu(p, m, c.id(), p::closeInventory);
        }));
    }

    private Long showcaseOf(org.bukkit.entity.Entity e) {
        if (!(e instanceof Interaction i)) return null;
        return i.getPersistentDataContainer().get(mgr.key(), PersistentDataType.LONG);
    }

    @EventHandler
    public void onInteract(PlayerInteractEntityEvent e) {
        Long id = showcaseOf(e.getRightClicked());
        if (id == null) return;
        e.setCancelled(true);
        click(e.getPlayer(), id);
    }

    @EventHandler
    public void onHit(EntityDamageByEntityEvent e) {
        Long id = showcaseOf(e.getEntity());
        if (id == null) return;
        e.setCancelled(true);
        if (e.getDamager() instanceof Player p) click(p, id);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) { cooldown.remove(e.getPlayer().getUniqueId()); }
}
