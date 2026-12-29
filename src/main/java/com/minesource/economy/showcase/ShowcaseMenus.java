package com.minesource.economy.showcase;

import com.minesource.economy.ah.AuctionService;
import com.minesource.economy.core.SourceEconomyPlugin;
import com.minesource.economy.core.Fmt;
import com.minesource.economy.core.Inv;
import com.minesource.economy.core.Msg;
import com.minesource.economy.core.Tasks;
import com.minesource.economy.gui.Btn;
import com.minesource.economy.gui.ConfirmMenu;
import com.minesource.economy.gui.EditMenu;
import com.minesource.economy.gui.Items;
import com.minesource.economy.gui.PagedMenu;
import com.minesource.economy.market.MarketHub;
import com.minesource.economy.market.MarketModels.Product;
import com.minesource.economy.showcase.ShowcaseService.Showcase;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.CompletableFuture;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

/** Admin GUI for showcases: list, edit and choose the specific shop items to rotate. */
final class ShowcaseMenus {
    private static final String[] TYPES = {"ALL", "BIN", "AUCTION"};

    private final SourceEconomyPlugin pl;
    private final ShowcaseService svc;
    private final ShowcaseManager mgr;
    private final ShowcaseModule module;

    ShowcaseMenus(SourceEconomyPlugin pl, ShowcaseService svc, ShowcaseManager mgr, ShowcaseModule module) {
        this.pl = pl;
        this.svc = svc;
        this.mgr = mgr;
        this.module = module;
    }

    void list(Player p, Runnable back) {
        new PagedMenu<Showcase>(pl, p, "&bVitrinas", svc::all, sc -> {
            ShowcaseManager.State st = mgr.state(sc.id());
            String now = st == null || st.cand == null ? "&8nada por ahora" : "&f" + (st.cand.name() == null ? st.cand.material() : st.cand.name());
            boolean auction = sc.source().equals(ShowcaseService.AUCTION);
            List<String> lore = new ArrayList<>();
            lore.add("&7Tipo: &f" + (auction ? "Subastas" : "Tienda (" + sc.market() + ")"));
            lore.add("&7Posición: &f" + sc.world() + " " + sc.x() + ", " + sc.y() + ", " + sc.z());
            lore.add("&7Rotación: &f" + Fmt.duration(sc.rotateSec() * 1000L));
            lore.add("&7Mostrando: " + now);
            lore.add("");
            lore.add("&e▸ Clic izquierdo: editar");
            lore.add("&e▸ Clic derecho: teletransportarte");
            return Items.of(auction ? Material.GOLD_BLOCK : Material.EMERALD_BLOCK, "&e" + sc.name() + (sc.enabled() ? "" : " &c(desactivada)"), lore);
        }, (sc, ci) -> {
            if (ci.right()) module.teleport(p, sc);
            else edit(p, sc.id(), () -> list(p, back));
        }).searchable(sc -> sc.name() + " " + sc.source() + " " + sc.world())
                .extras(() -> List.of(
                        Btn.of(47, Items.of(Material.GOLD_BLOCK, "&6Nueva vitrina de subastas", "&7Se crea sobre el bloque", "&7que estás mirando.", "", "&e▸ Clic para crear"), () -> {
                            p.closeInventory();
                            module.createAtLook(p, ShowcaseService.AUCTION, null, 60);
                        }),
                        Btn.of(51, Items.of(Material.EMERALD_BLOCK, "&aNueva vitrina de tienda", "&7Se crea sobre el bloque", "&7que estás mirando (tienda principal).", "", "&e▸ Clic para crear"), () -> {
                            p.closeInventory();
                            module.createAtLook(p, ShowcaseService.SHOP, null, 60);
                        })))
                .back(back).load();
    }

    private CompletableFuture<Void> save(long id, String col, Object v, Player p) {
        return svc.set(p.getName(), id, col, v).thenAccept(x -> Tasks.sync(mgr::reload));
    }

    void edit(Player p, long id, Runnable back) {
        svc.get(id).whenComplete((sc, t) -> Tasks.sync(() -> {
            if (t != null || sc == null) { back.run(); return; }
            Runnable reload = () -> edit(p, id, back);
            boolean auction = sc.source().equals(ShowcaseService.AUCTION);
            EditMenu m = new EditMenu(pl, p, "&bVitrina: " + sc.name(), reload);
            m.field(Material.NAME_TAG, "Nombre", sc.name(), "Nombre (letras, números, - y _)", s -> save(id, "name", s, p));
            m.action(Material.COMPARATOR, "&eTipo: &f" + (auction ? "Subastas" : "Tienda"),
                    List.of("&7Qué muestra esta vitrina.", "", "&e▸ Clic para cambiar a " + (auction ? "Tienda" : "Subastas")), ci -> {
                        if (auction) {
                            if (pl.module("shop") == null && pl.module("markets") == null) { Msg.send(p, "module-disabled"); return; }
                            MarketHub.of(pl).service.shop().whenComplete((shop, e) -> Tasks.sync(() -> {
                                if (e != null || shop == null) { Msg.send(p, "market-not-found"); return; }
                                String market = sc.market() != null ? sc.market() : shop.id();
                                svc.set(p.getName(), id, "market", market).thenCompose(x -> svc.set(p.getName(), id, "source", "SHOP"))
                                        .whenComplete((r, e2) -> Tasks.sync(() -> { if (e2 != null) Msg.error(p, e2); mgr.reload(); reload.run(); }));
                            }));
                        } else {
                            save(id, "source", "AUCTION", p).whenComplete((r, e) -> Tasks.sync(reload));
                        }
                    });
            if (auction) {
                String cat = sc.category() == null ? "todas" : sc.category();
                m.action(Material.CHEST, "&eCategoría: &f" + cat, List.of("&7Solo subastas de esta categoría.", "", "&e▸ Clic para cambiar"), ci -> {
                    List<String> opts = new ArrayList<>();
                    opts.add(null);
                    opts.addAll(Arrays.asList(AuctionService.CATEGORIES));
                    int i = opts.indexOf(sc.category());
                    String next = opts.get((i + 1) % opts.size());
                    save(id, "category", next, p).whenComplete((r, e) -> Tasks.sync(reload));
                });
                m.action(Material.NAME_TAG, "&eTipo de anuncio: &f" + sc.auctionType(), List.of("&7ALL, BIN (compra ya) o AUCTION (pujas).", "", "&e▸ Clic para cambiar"), ci -> {
                    int i = Arrays.asList(TYPES).indexOf(sc.auctionType());
                    save(id, "auction_type", TYPES[(i + 1) % TYPES.length], p).whenComplete((r, e) -> Tasks.sync(reload));
                });
            } else {
                m.field(Material.BARREL, "Tienda / mercado", String.valueOf(sc.market()), "Id del mercado (ej: shop)", s -> save(id, "market", s.trim().toLowerCase(), p));
                int n = sc.productSet().size();
                m.action(Material.HOPPER, "&eProductos: &f" + (n == 0 ? "todos" : n + " elegidos"),
                        List.of("&7Elige qué productos rotan.", "&7Sin elegir = todos los de la tienda.", "", "&e▸ Clic para elegir", "&e▸ Clic derecho: mostrar todos"), ci -> {
                            if (ci.right()) save(id, "product_ids", null, p).whenComplete((r, e) -> Tasks.sync(reload));
                            else pick(p, id, sc.market(), reload);
                        });
            }
            m.field(Material.CLOCK, "Rotación (segundos)", String.valueOf(sc.rotateSec()), "Segundos entre cambios (mínimo 10)", s -> save(id, "rotate_sec", s, p));
            m.toggle(Material.OAK_SIGN, "Texto sobre el objeto", sc.label(), () -> save(id, "label", !sc.label(), p));
            m.toggle(Material.LIME_DYE, "Vitrina activa", sc.enabled(), () -> save(id, "enabled", !sc.enabled(), p));
            m.action(Material.NETHER_STAR, "&aRotar ahora", List.of("&7Cambia el objeto mostrado ya."), ci -> { mgr.forceRotate(id); Msg.send(p, "showcase-refreshed"); });
            m.action(Material.ENDER_PEARL, "&bIr a la vitrina", List.of("&7Te teletransporta."), ci -> module.teleport(p, sc));
            m.action(Material.TNT, "&cEliminar vitrina", List.of("&7Quita la vitrina y su objeto flotante."), ci ->
                    ConfirmMenu.ask(pl, p, "&cEliminar " + sc.name(), List.of("&7Se elimina la vitrina del mundo."), () -> {
                        module.delete(p, sc);
                        Tasks.later(10L, back);
                    }, reload));
            m.back(back).open();
        }));
    }

    /** Multi-select of the shop products this showcase may rotate through. */
    private void pick(Player p, long id, String market, Runnable back) {
        if (market == null) { Msg.send(p, "market-not-found"); back.run(); return; }
        MarketHub hub = MarketHub.of(pl);
        AtomicReference<Set<Long>> chosen = new AtomicReference<>(new HashSet<>());
        new PagedMenu<Product>(pl, p, "&bProductos de la vitrina", () -> svc.get(id).thenCompose(sc -> {
            chosen.set(sc == null ? new HashSet<>() : sc.productSet());
            return hub.service.products(market, null, false);
        }), pr -> {
            ItemStack base = Inv.decodeOr(pr.itemData(), pr.material());
            boolean on = chosen.get().contains(pr.id());
            ItemStack it = Items.withLore(base, "", on ? "&a✔ Incluido en la rotación" : "&7No incluido", "&e▸ Clic para " + (on ? "quitar" : "incluir"));
            return on ? Items.glow(it) : it;
        }, (pr, ci) -> svc.toggleProduct(p.getName(), id, pr.id()).whenComplete((r, t) -> Tasks.sync(() -> {
            mgr.reload();
            pick(p, id, market, back);
        }))).searchable(pr -> String.valueOf(pr.name()) + " " + pr.material()).back(back).load();
    }
}
