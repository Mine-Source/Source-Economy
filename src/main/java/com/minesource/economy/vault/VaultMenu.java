package com.minesource.economy.vault;

import com.minesource.economy.core.SourceEconomyPlugin;
import com.minesource.economy.core.Inv;
import com.minesource.economy.core.Money;
import com.minesource.economy.core.Msg;
import com.minesource.economy.core.Tasks;
import com.minesource.economy.gui.ClickInfo;
import com.minesource.economy.gui.ConfirmMenu;
import com.minesource.economy.gui.Items;
import com.minesource.economy.gui.Menu;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;

/**
 * Personal vault: up to 8 pages of 45 real item slots (row 1 holds the page tabs and the Go Back / Close button).
 * Items move freely in and out like in a chest. Poka-Yoke rules:
 * one open session per vault (no two people editing the same pages), blacklisted items are refused on every path
 * (click, shift-click, number key, drag), the header row can never be touched, double-click gathering is disabled,
 * a page is saved after every change and on close, saving is skipped while another page is loading
 * (so a close during loading can never wipe a page) and unreadable stored items are preserved as placeholders.
 */
public final class VaultMenu extends Menu {
    private static final int FIRST = 9;
    private static final String PLACEHOLDER = "§cObjeto no válido §7(se conserva)";
    private static final Map<UUID, VaultMenu> OPEN = new ConcurrentHashMap<>();
    private static final Map<UUID, Integer> LAST = new ConcurrentHashMap<>();

    private final VaultService svc;
    private final UUID owner;
    private final String ownerName;
    private final NamespacedKey rawKey;
    private int page;
    private boolean loading = true;
    private boolean shown;
    private boolean savePending;
    private boolean closed;
    private int contentPage = -1;
    private Set<Integer> unlocked = new HashSet<>();
    private String lastSaved = "";

    VaultMenu(SourceEconomyPlugin pl, VaultService svc, Player viewer, UUID owner, String ownerName, Runnable back) {
        super(pl, viewer, viewer.getUniqueId().equals(owner) ? "&5Bóveda" : "&5Bóveda de " + ownerName, 6);
        this.svc = svc;
        this.owner = owner;
        this.ownerName = ownerName;
        this.parent = back;
        this.rawKey = new NamespacedKey(pl, "vault_raw");
        this.page = Math.max(1, Math.min(svc.maxPages(), LAST.getOrDefault(owner, 1)));
    }

    static void flushAll() {
        for (VaultMenu m : OPEN.values().toArray(new VaultMenu[0])) m.flush();
    }

    // ------------------------------------------------------------------ lifecycle

    @Override
    public void open() {
        VaultMenu other = OPEN.get(owner);
        if (other != null && other != this && other.viewer.isOnline() && other.viewer.getOpenInventory().getTopInventory().getHolder() == other
                && !other.viewer.getUniqueId().equals(viewer.getUniqueId())) {
            Msg.send(viewer, "vault-busy", ownerName);
            return;
        }
        OPEN.put(owner, this);
        closed = false;
        loadPage(page);
    }

    @Override
    protected void render() { renderHeader(); }

    @Override
    public void refresh() { if (shown) renderHeader(); }

    private void loadPage(int target) {
        loading = true;
        svc.load(owner, target).whenComplete((data, t) -> Tasks.sync(() -> {
            if (t != null) {
                Msg.error(viewer, t);
                if (!shown) OPEN.remove(owner, this);
                loading = false;
                return;
            }
            if (closed || !viewer.isOnline() || (shown && viewer.getOpenInventory().getTopInventory().getHolder() != this)) {
                loading = false;
                return;
            }
            fill(data.raw());
            unlocked = new HashSet<>(data.unlocked());
            unlocked.add(1);
            for (int i = 1; i <= svc.freePages(); i++) unlocked.add(i);
            Player ownerOnline = Bukkit.getPlayer(owner);
            if (ownerOnline != null) for (int i = 2; i <= svc.maxPages(); i++) if (ownerOnline.hasPermission("sourceeconomy.vault.page." + i)) unlocked.add(i);
            page = target;
            contentPage = target;
            LAST.put(owner, target);
            lastSaved = Arrays.toString(snapshot());
            loading = false;
            renderHeader();
            if (!shown) {
                shown = true;
                open = true;
                viewer.openInventory(inv);
            }
        }));
    }

    private void fill(String[] raw) {
        for (int i = 0; i < VaultService.SLOTS; i++) {
            String r = raw[i];
            if (r == null) { inv.setItem(FIRST + i, null); continue; }
            ItemStack it = Inv.decode(r);
            if (it == null || it.getType().isAir()) it = placeholder(r);
            inv.setItem(FIRST + i, it);
        }
    }

    private ItemStack placeholder(String raw) {
        ItemStack it = new ItemStack(Material.BARRIER);
        ItemMeta m = it.getItemMeta();
        if (m != null) {
            m.setDisplayName(PLACEHOLDER);
            m.setLore(List.of("§7No se pudo leer este objeto (¿versión o plugin distinto?).", "§7Sigue guardado: no lo muevas si quieres conservarlo."));
            m.getPersistentDataContainer().set(rawKey, PersistentDataType.STRING, raw);
            it.setItemMeta(m);
        }
        return it;
    }

    private String rawOf(ItemStack it) {
        if (it.getType() == Material.BARRIER && it.hasItemMeta()) {
            String stored = it.getItemMeta().getPersistentDataContainer().get(rawKey, PersistentDataType.STRING);
            if (stored != null) return stored;
        }
        return VaultService.encode(it);
    }

    private String[] snapshot() {
        String[] raw = new String[VaultService.SLOTS];
        for (int i = 0; i < raw.length; i++) {
            ItemStack it = inv.getItem(FIRST + i);
            if (!Inv.isEmpty(it)) raw[i] = rawOf(it);
        }
        return raw;
    }

    /** Submits a save of the page currently shown. No-op while loading or when nothing changed. */
    private java.util.concurrent.CompletableFuture<Void> saveNow() {
        if (loading || contentPage < 0) return java.util.concurrent.CompletableFuture.completedFuture(null);
        String[] raw = snapshot();
        String sig = Arrays.toString(raw);
        if (sig.equals(lastSaved)) return java.util.concurrent.CompletableFuture.completedFuture(null);
        lastSaved = sig;
        return svc.save(owner, contentPage, raw).whenComplete((r, t) -> {
            if (t != null) {
                lastSaved = "";
                plugin.getLogger().severe("No se pudo guardar la bóveda de " + ownerName + " (página " + contentPage + "): " + t);
            }
        });
    }

    private void markDirty() {
        if (savePending) return;
        savePending = true;
        Tasks.later(2L, () -> { savePending = false; saveNow(); });
    }

    /** Blocking save used at shutdown. */
    void flush() {
        try { saveNow().get(10, TimeUnit.SECONDS); } catch (Exception e) { plugin.getLogger().warning("flush de bóveda: " + e); }
    }

    @Override
    public void onClose() {
        super.onClose();
        closed = true;
        saveNow();
        OPEN.remove(owner, this);
    }

    // ------------------------------------------------------------------ header (tabs + navigation)

    private void renderHeader() {
        for (int i = 0; i < FIRST; i++) { inv.setItem(i, null); }
        nav(0);
        for (int p = 1; p <= 8; p++) {
            final int n = p;
            if (n > svc.maxPages()) { put(n, Items.pane("GRAY"), null); continue; }
            boolean cur = n == page;
            if (unlocked.contains(n)) {
                ItemStack it = Items.of(Material.ENDER_CHEST, (cur ? "&a▶ " : "&e") + "Página " + n,
                        cur ? "&aEstás aquí" : "&7Clic para abrir", "", "&8Guarda objetos reales.", "&8Se guarda solo al moverlos.");
                if (cur) Items.glow(it);
                set(n, it, c -> openTab(n));
            } else {
                String price = Money.fmt(svc.currency(), svc.price(n));
                set(n, Items.of(Material.RED_STAINED_GLASS_PANE, "&cPágina " + n + " bloqueada", "&7Precio: " + price, "",
                        viewer.getUniqueId().equals(owner) ? "&e▸ Clic para desbloquear" : "&e▸ Clic para desbloquear gratis (admin)"), c -> openTab(n));
            }
        }
    }

    private void openTab(int n) {
        if (loading || n == page) return;
        if (unlocked.contains(n)) {
            saveNow();
            loadPage(n);
            return;
        }
        boolean self = viewer.getUniqueId().equals(owner);
        boolean admin = viewer.hasPermission("sourceeconomy.vault.admin");
        if (!self && !admin) return;
        saveNow();
        Runnable reopen = () -> new VaultMenu(plugin, svc, viewer, owner, ownerName, parent).open();
        List<String> lore = self
                ? List.of("&7Página &f" + n, "&7Precio: " + Money.fmt(svc.currency(), svc.price(n)), "&8Se cobra una sola vez.")
                : List.of("&7Página &f" + n + " &7de &f" + ownerName, "&aGratis (administrador)");
        ConfirmMenu.ask(plugin, viewer, "&5Desbloquear página " + n, lore, () ->
                svc.unlock(viewer.getUniqueId(), owner, n, !self, viewer.getName()).whenComplete((r, t) -> Tasks.sync(() -> {
                    if (t != null) Msg.error(viewer, t); else Msg.send(viewer, "vault-unlocked", n);
                    LAST.put(owner, t == null ? n : page);
                    reopen.run();
                })), reopen);
    }

    // ------------------------------------------------------------------ item movement

    private boolean ok(ItemStack it) {
        if (svc.allowed(it)) return true;
        Msg.send(viewer, "vault-blacklisted");
        return false;
    }

    @Override
    public boolean allowsDrag() { return true; }

    @Override
    public boolean handleRaw(InventoryClickEvent e) {
        int raw = e.getRawSlot();
        int top = inv.getSize();
        ClickType ct = e.getClick();
        if (loading || ct == ClickType.DOUBLE_CLICK || ct == ClickType.CREATIVE || ct == ClickType.UNKNOWN
                || ct == ClickType.WINDOW_BORDER_LEFT || ct == ClickType.WINDOW_BORDER_RIGHT) {
            e.setCancelled(true);
            return true;
        }
        if (raw >= 0 && raw < FIRST) {
            e.setCancelled(true);
            if (e.getWhoClicked() instanceof Player p) handleTop(new ClickInfo(p, ct, raw, e.getCurrentItem(), e.getCursor()));
            return true;
        }
        if (raw < 0) return true;
        boolean inStorage = raw < top;
        if (ct == ClickType.SHIFT_LEFT || ct == ClickType.SHIFT_RIGHT) {
            if (!inStorage) { e.setCancelled(true); quickDeposit(e); }
            else markDirty();
            return true;
        }
        if (inStorage) {
            if (ct == ClickType.NUMBER_KEY) {
                ItemStack hot = e.getHotbarButton() >= 0 ? viewer.getInventory().getItem(e.getHotbarButton()) : null;
                if (!ok(hot)) { e.setCancelled(true); return true; }
            } else if (ct == ClickType.SWAP_OFFHAND) {
                if (!ok(viewer.getInventory().getItemInOffHand())) { e.setCancelled(true); return true; }
            } else {
                ItemStack cursor = e.getCursor();
                if (!Inv.isEmpty(cursor) && !ok(cursor)) { e.setCancelled(true); return true; }
            }
            markDirty();
        }
        return true;
    }

    private void quickDeposit(InventoryClickEvent e) {
        ItemStack cur = e.getCurrentItem();
        if (Inv.isEmpty(cur) || !ok(cur)) return;
        int left = cur.getAmount();
        int max = cur.getMaxStackSize();
        for (int s = FIRST; s < inv.getSize() && left > 0; s++) {
            ItemStack t = inv.getItem(s);
            if (Inv.isEmpty(t) || !t.isSimilar(cur)) continue;
            int room = t.getMaxStackSize() - t.getAmount();
            if (room <= 0) continue;
            int mv = Math.min(room, left);
            ItemStack n = t.clone();
            n.setAmount(t.getAmount() + mv);
            inv.setItem(s, n);
            left -= mv;
        }
        for (int s = FIRST; s < inv.getSize() && left > 0; s++) {
            if (!Inv.isEmpty(inv.getItem(s))) continue;
            ItemStack n = cur.clone();
            n.setAmount(Math.min(left, max));
            inv.setItem(s, n);
            left -= n.getAmount();
        }
        if (left <= 0) e.setCurrentItem(null);
        else { ItemStack rest = cur.clone(); rest.setAmount(left); e.setCurrentItem(rest); }
        markDirty();
        viewer.updateInventory();
    }

    @Override
    public void handleDrag(InventoryDragEvent e) {
        if (loading) { e.setCancelled(true); return; }
        boolean touchesTop = false;
        for (int raw : e.getRawSlots()) {
            if (raw < FIRST) { e.setCancelled(true); return; }
            if (raw < inv.getSize()) touchesTop = true;
        }
        if (!touchesTop) return;
        ItemStack dragged = e.getOldCursor();
        if (!Inv.isEmpty(dragged) && !ok(dragged)) { e.setCancelled(true); return; }
        markDirty();
    }
}
