package com.minesource.economy.showcase;

import com.minesource.economy.core.Chat;
import com.minesource.economy.core.SourceEconomyPlugin;
import com.minesource.economy.core.Fmt;
import com.minesource.economy.core.Inv;
import com.minesource.economy.core.Money;
import com.minesource.economy.core.Tasks;
import com.minesource.economy.showcase.ShowcaseService.Cand;
import com.minesource.economy.showcase.ShowcaseService.Showcase;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.entity.Display;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Interaction;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.entity.TextDisplay;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.util.Transformation;
import org.joml.AxisAngle4f;
import org.joml.Vector3f;

/**
 * Runtime of the showcases: physical item displays above a block, rotating through the auctions / shop products
 * without ever showing the same thing in two showcases at once. Everything here runs on the main thread.
 * Rules (Poka-Yoke): a candidate is claimed atomically on the main thread, so two showcases can never pick the same
 * one; the least recently shown candidate wins (even rotation); a showcase never repeats its own recent items while
 * there are alternatives; ended auctions / removed products are swapped out within 10 seconds; entities are
 * non-persistent and re-created when invalid, so crashes or chunk unloads cannot leave duplicates behind.
 */
public final class ShowcaseManager {
    static final class State {
        Showcase sc;
        Cand cand;
        long nextAt;
        boolean refreshing;
        float angle;
        String lastText = "";
        final Deque<String> history = new ArrayDeque<>();
        UUID item, text, hit;

        String ref() { return cand == null ? null : cand.ref(); }
    }

    private final SourceEconomyPlugin pl;
    private final ShowcaseService svc;
    private final NamespacedKey key;
    private final Map<Long, State> states = new ConcurrentHashMap<>();
    private final Map<String, Long> lastShown = new HashMap<>();
    private final Random rnd = new Random();
    private boolean validating;

    ShowcaseManager(SourceEconomyPlugin pl, ShowcaseService svc) {
        this.pl = pl;
        this.svc = svc;
        this.key = new NamespacedKey(pl, "showcase_id");
    }

    NamespacedKey key() { return key; }

    State state(long id) { return states.get(id); }

    // ------------------------------------------------------------------ sync with the database

    /** Re-reads every showcase from the database and reconciles the runtime. */
    void reload() {
        reloadAsync();
    }

    CompletableFuture<Void> reloadAsync() {
        CompletableFuture<Void> result = new CompletableFuture<>();
        svc.all().whenComplete((list, failure) -> Tasks.sync(() -> {
            if (failure != null) {
                result.completeExceptionally(failure);
                return;
            }
            if (list == null) {
                result.completeExceptionally(new IllegalStateException("Showcase reload returned no rows"));
                return;
            }
            Set<Long> seen = new HashSet<>();
            for (Showcase sc : list) {
                seen.add(sc.id());
                State st = states.get(sc.id());
                if (st == null) {
                    st = new State();
                    st.sc = sc;
                    states.put(sc.id(), st);
                } else {
                    Showcase old = st.sc;
                    st.sc = sc;
                    boolean moved = !old.world().equals(sc.world()) || old.x() != sc.x() || old.y() != sc.y() || old.z() != sc.z();
                    boolean repool = !old.source().equals(sc.source()) || !String.valueOf(old.market()).equals(String.valueOf(sc.market()))
                            || !String.valueOf(old.productIds()).equals(String.valueOf(sc.productIds())) || !String.valueOf(old.category()).equals(String.valueOf(sc.category()))
                            || !old.auctionType().equals(sc.auctionType()) || old.enabled() != sc.enabled();
                    if (moved) despawn(st);
                    if (repool) { st.cand = null; st.history.clear(); st.nextAt = 0; }
                    st.lastText = "";
                }
            }
            for (Long id : new ArrayList<>(states.keySet())) {
                if (!seen.contains(id)) remove(id);
            }
            result.complete(null);
        }));
        return result;
    }

    void remove(long id) {
        State st = states.remove(id);
        if (st != null) despawn(st);
    }

    void forceRotate(long id) {
        State st = states.get(id);
        if (st != null) { st.nextAt = 0; st.history.clear(); }
    }

    void shutdown() {
        for (State st : states.values()) despawn(st);
        states.clear();
    }

    // ------------------------------------------------------------------ main loop (every second)

    void tick() {
        long now = System.currentTimeMillis();
        for (State st : states.values()) {
            Showcase sc = st.sc;
            if (!sc.enabled()) { despawn(st); continue; }
            World w = Bukkit.getWorld(sc.world());
            if (w == null || !w.isChunkLoaded(sc.x() >> 4, sc.z() >> 4)) continue;
            if (now >= st.nextAt && !st.refreshing) rotate(st);
            ensureEntities(st, w);
            spin(st);
            updateLabel(st, now);
        }
        if (lastShown.size() > 5000) {
            long cutoff = now - 86_400_000L;
            lastShown.values().removeIf(v -> v < cutoff);
        }
    }

    /** Every 10 s: swap out anything that was sold, expired or removed. */
    void validate() {
        if (validating) return;
        Set<String> refs = new HashSet<>();
        for (State st : states.values()) if (st.ref() != null) refs.add(st.ref());
        if (refs.isEmpty()) return;
        validating = true;
        svc.invalid(refs).whenComplete((bad, t) -> Tasks.sync(() -> {
            validating = false;
            if (t != null || bad == null || bad.isEmpty()) return;
            for (State st : states.values()) {
                if (st.ref() != null && bad.contains(st.ref())) { st.cand = null; st.nextAt = 0; st.lastText = ""; }
            }
        }));
    }

    // ------------------------------------------------------------------ rotation

    private void rotate(State st) {
        st.refreshing = true;
        final Showcase sc = st.sc;
        svc.pool(sc).whenComplete((pool, t) -> Tasks.sync(() -> {
            st.refreshing = false;
            if (states.get(sc.id()) != st) return;
            st.nextAt = System.currentTimeMillis() + Math.max(10, st.sc.rotateSec()) * 1000L;
            if (t != null || pool == null) { st.cand = null; return; }
            pick(st, pool);
        }));
    }

    private void pick(State st, List<Cand> pool) {
        Set<String> others = new HashSet<>();
        for (State o : states.values()) if (o != st && o.ref() != null) others.add(o.ref());
        List<Cand> free = new ArrayList<>();
        for (Cand c : pool) if (!others.contains(c.ref())) free.add(c);
        if (free.isEmpty()) {
            boolean stillThere = false;
            if (st.ref() != null) for (Cand c : pool) if (c.ref().equals(st.ref())) { stillThere = true; st.cand = c; }
            if (!stillThere) { st.cand = null; st.lastText = ""; }
            return;
        }
        String cur = st.ref();
        List<Cand> fresh = new ArrayList<>();
        for (Cand c : free) if (!st.history.contains(c.ref()) && !c.ref().equals(cur)) fresh.add(c);
        List<Cand> use = fresh;
        if (use.isEmpty()) for (Cand c : free) if (!c.ref().equals(cur)) use.add(c);
        if (use.isEmpty()) use = free;
        long min = Long.MAX_VALUE;
        for (Cand c : use) min = Math.min(min, lastShown.getOrDefault(c.ref(), 0L));
        List<Cand> ties = new ArrayList<>();
        for (Cand c : use) if (lastShown.getOrDefault(c.ref(), 0L) == min) ties.add(c);
        Cand chosen = ties.get(rnd.nextInt(ties.size()));
        if (chosen.ref().equals(cur)) { st.cand = chosen; return; }
        st.cand = chosen;
        lastShown.put(chosen.ref(), System.currentTimeMillis());
        st.history.addLast(chosen.ref());
        int keep = Math.max(1, Math.min(5, pool.size() / 2));
        while (st.history.size() > keep) st.history.pollFirst();
        st.lastText = "";
        Entity e = st.item == null ? null : Bukkit.getEntity(st.item);
        if (e instanceof ItemDisplay d) d.setItemStack(stackOf(chosen));
    }

    // ------------------------------------------------------------------ entities

    private ItemStack stackOf(Cand c) {
        if (c == null) {
            return new ItemStack(Material.BARRIER);
        }
        ItemStack it = Inv.decodeOr(c.itemData(), c.material());
        it.setAmount(1);
        return it;
    }

    private boolean valid(UUID id) {
        if (id == null) return false;
        Entity e = Bukkit.getEntity(id);
        return e != null && e.isValid();
    }

    private void ensureEntities(State st, World w) {
        if (valid(st.item) && valid(st.text) && valid(st.hit)) return;
        despawn(st);
        Showcase sc = st.sc;
        double cx = sc.x() + 0.5, cz = sc.z() + 0.5;
        ItemStack stack = stackOf(st.cand);
        ItemDisplay item = w.spawn(new Location(w, cx, sc.y() + 1.45, cz), ItemDisplay.class, d -> {
            d.setPersistent(false);
            d.setItemStack(stack);
            d.setItemDisplayTransform(ItemDisplay.ItemDisplayTransform.GROUND);
            d.setBrightness(new Display.Brightness(15, 15));
            d.setViewRange(0.6f);
            d.setInterpolationDuration(20);
            d.setTransformation(new Transformation(new Vector3f(0f, 0f, 0f), new AxisAngle4f(0f, 0f, 1f, 0f), new Vector3f(1.1f, 1.1f, 1.1f), new AxisAngle4f(0f, 0f, 1f, 0f)));
        });
        TextDisplay text = w.spawn(new Location(w, cx, sc.y() + 2.1, cz), TextDisplay.class, t -> {
            t.setPersistent(false);
            t.setViewRange(0.5f);
            t.setBillboard(Display.Billboard.CENTER);
        });
        Interaction hit = w.spawn(new Location(w, cx, sc.y() + 1.0, cz), Interaction.class, i -> {
            i.setPersistent(false);
            i.setInvulnerable(true);
            i.setInteractionWidth(0.95f);
            i.setInteractionHeight(1.4f);
            i.setResponsive(true);
            i.getPersistentDataContainer().set(key, PersistentDataType.LONG, sc.id());
        });
        st.item = item.getUniqueId();
        st.text = text.getUniqueId();
        st.hit = hit.getUniqueId();
        st.lastText = "";
    }

    private void despawn(State st) {
        for (UUID u : new UUID[]{st.item, st.text, st.hit}) {
            if (u == null) continue;
            Entity e = Bukkit.getEntity(u);
            if (e != null) e.remove();
        }
        st.item = st.text = st.hit = null;
    }

    private void spin(State st) {
        Entity e = st.item == null ? null : Bukkit.getEntity(st.item);
        if (!(e instanceof ItemDisplay d)) return;
        st.angle = (st.angle + 2.0943951f) % 6.2831855f;
        d.setInterpolationDelay(0);
        d.setInterpolationDuration(20);
        d.setTransformation(new Transformation(new Vector3f(0f, 0f, 0f), new AxisAngle4f(st.angle, 0f, 1f, 0f), new Vector3f(1.1f, 1.1f, 1.1f), new AxisAngle4f(0f, 0f, 1f, 0f)));
    }

    private void updateLabel(State st, long now) {
        Entity e = st.text == null ? null : Bukkit.getEntity(st.text);
        if (!(e instanceof TextDisplay td)) return;
        String txt = st.sc.label() ? labelOf(st, now) : "";
        if (txt.equals(st.lastText)) return;
        st.lastText = txt;
        if (txt.isEmpty()) { td.setText(""); return; }
        Chat.setText(td, txt);
    }

    private String labelOf(State st, long now) {
        Cand c = st.cand;
        if (c == null) {
            return st.sc.source().equals(ShowcaseService.AUCTION) ? "&7Sin subastas\n&7disponibles" : "&7Sin productos\n&7disponibles";
        }
        String name = c.name() == null || c.name().isBlank() ? Inv.pretty(Material.matchMaterial(c.material()) == null ? Material.STONE : Material.matchMaterial(c.material())) : c.name();
        StringBuilder sb = new StringBuilder("&e&l").append(name);
        if (c.amount() > 1) sb.append(" &7x").append(c.amount());
        sb.append('\n');
        if (c.kind().equals(ShowcaseService.AUCTION)) {
            sb.append(c.bin() ? "&7Compra ya: " : "&7Puja actual: ").append(Money.fmt(c.currency(), c.price())).append('\n');
            sb.append("&8Termina en &f").append(Fmt.duration(Math.max(0L, c.ends() - now)));
        } else {
            sb.append("&7Precio: ").append(Money.fmt(c.currency(), c.price())).append('\n');
            sb.append("&8Tienda");
        }
        sb.append("\n&a▸ Clic para ver");
        return sb.toString();
    }
}
