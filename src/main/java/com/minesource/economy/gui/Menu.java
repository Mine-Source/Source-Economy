package com.minesource.economy.gui;

import com.minesource.economy.core.SourceEconomyPlugin;
import com.minesource.economy.core.Msg;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;

/** Base GUI. All clicks are cancelled; only registered buttons act. Identified by InventoryHolder (version independent). */
public abstract class Menu implements InventoryHolder {
    protected final SourceEconomyPlugin plugin;
    protected final Player viewer;
    protected final Inventory inv;
    private final Map<Integer, Consumer<ClickInfo>> actions = new HashMap<>();
    private long lastClick;
    protected boolean open;
    protected Runnable parent;

    /** Stable id used by menus.yml (derived from the class and method that opened the menu). */
    protected final String menuId;
    /** The menus.yml section of this menu (null when there is none or it is disabled). */
    protected final ConfigurationSection section;

    protected Menu(SourceEconomyPlugin plugin, Player viewer, String title, int rows) {
        this(plugin, viewer, title, rows, null);
    }

    protected Menu(SourceEconomyPlugin plugin, Player viewer, String title, int rows, String forcedId) {
        this.plugin = plugin;
        this.viewer = viewer;
        this.menuId = forcedId != null ? forcedId : MenuCfg.deriveId();
        ConfigurationSection sec = forcedId != null ? null : MenuCfg.section(menuId);
        int r = Math.max(1, Math.min(6, rows));
        String t = title;
        if (sec != null) {
            int rr = sec.getInt("rows", 0);
            if (rr >= 1 && rr <= 6) r = rr;
            else if (sec.contains("rows")) MenuCfg.warnOnce("rows:" + menuId, "'rows' de '" + menuId + "' debe estar entre 1 y 6");
            String tt = sec.getString("title");
            if (tt != null && !tt.isBlank()) t = MenuCfg.plain(viewer, tt).replace("{default}", title);
        }
        this.section = sec;
        if (forcedId == null) MenuCfg.seen(menuId, title, rows);
        String painted = com.minesource.economy.gui.Theme.paintTitle(t);
        if (painted.length() > 190) painted = painted.substring(0, 190);
        this.inv = Bukkit.createInventory(this, r * 9, painted);
    }

    /** Slots that hold changing content (lists, grids): they are not recorded in menus.yml. */
    protected boolean isDynamic(int slot) { return false; }

    protected abstract void render();

    public Menu back(Runnable parent) { this.parent = parent; return this; }

    public void open() {
        inv.clear();
        actions.clear();
        render();
        open = true;
        viewer.openInventory(inv);
    }

    /** Re-render in place (only if still open). */
    public void refresh() {
        if (!open) return;
        inv.clear();
        actions.clear();
        render();
    }

    /** Raw placement (no menus.yml processing). A slot without action also drops any stale action. */
    protected void put(int slot, ItemStack it, Consumer<ClickInfo> action) {
        if (slot < 0 || slot >= inv.getSize()) return;
        inv.setItem(slot, it);
        if (action != null) actions.put(slot, action); else actions.remove(slot);
    }

    protected void set(int slot, ItemStack it, Consumer<ClickInfo> action) {
        ConfigurationSection b = section == null ? null : section.getConfigurationSection("buttons." + slot);
        if (b == null || !MenuCfg.hasOverrides(b)) {
            put(slot, it, action);
            if (!menuId.startsWith("custom:") && !isDynamic(slot)) MenuCfg.seenButton(menuId, slot, it);
            return;
        }
        if (b.getBoolean("hide", false)) return;
        ItemStack styled = MenuCfg.restyle(viewer, it, b);
        Consumer<ClickInfo> act = MenuCfg.wrap(viewer, b, action, this);
        for (int s : MenuCfg.slots(b, slot, inv.getSize())) put(s, styled, act);
    }

    protected void set(int slot, ItemStack it) { set(slot, it, null); }

    protected void fillBorder() {
        int n = inv.getSize();
        ItemStack f = MenuCfg.filler(section, Items.filler(), false);
        if (f == null) return;
        for (int i = 0; i < n; i++) {
            if (i < 9 || i >= n - 9 || i % 9 == 0 || i % 9 == 8) inv.setItem(i, f);
        }
    }

    protected void fillEmpty() {
        ItemStack f = MenuCfg.filler(section, Items.filler(), false);
        if (f == null) return;
        for (int i = 0; i < inv.getSize(); i++) if (inv.getItem(i) == null) inv.setItem(i, f);
    }

    /** Fill with a tinted pane (category frames). Only a per-menu "filler" in menus.yml can override it. */
    protected void fillEmpty(ItemStack f) {
        ItemStack use = MenuCfg.filler(section, f, true);
        if (use == null) return;
        for (int i = 0; i < inv.getSize(); i++) if (inv.getItem(i) == null) inv.setItem(i, use);
    }

    protected void backButton(int slot) {
        if (parent != null) set(slot, Items.of(Material.ARROW, "&e◀ Volver", "&8Regresa al menú anterior"), c -> parent.run());
    }

    /** Hypixel rule: one button at the bottom centre. Sub-menus get "Volver", root menus get "Cerrar" - never both. */
    protected void nav(int slot) {
        if (parent != null) {
            ItemStack it = Items.of(Material.ARROW, "&a◀ Volver", "&7Regresa al menú anterior");
            ConfigurationSection g = MenuCfg.global("back-item");
            if (g != null) it = MenuCfg.restyle(viewer, it, g);
            put(slot, it, c -> parent.run());
            if (section != null) applyButtonOverride(slot, it, c -> parent.run());
        } else {
            ItemStack it = Items.of(Material.BARRIER, "&c✖ Cerrar");
            ConfigurationSection g = MenuCfg.global("close-item");
            if (g != null) it = MenuCfg.restyle(viewer, it, g);
            put(slot, it, c -> viewer.closeInventory());
            if (section != null) applyButtonOverride(slot, it, c -> viewer.closeInventory());
        }
    }

    /** Lets menus.yml move/restyle/hide the navigation button like any other button. */
    private void applyButtonOverride(int slot, ItemStack it, Consumer<ClickInfo> action) {
        ConfigurationSection b = section.getConfigurationSection("buttons." + slot);
        if (b == null || !MenuCfg.hasOverrides(b)) return;
        put(slot, null, null);
        set(slot, it, action);
    }

    protected int navSlot() { return inv.getSize() - 5; }

    protected void closeButton(int slot) {
        set(slot, Items.of(Material.BARRIER, "&c✖ Cerrar", "&8Cierra este menú"), c -> viewer.closeInventory());
    }

    public void handleTop(ClickInfo ci) {
        long now = System.currentTimeMillis();
        if (now - lastClick < 120) return;
        lastClick = now;
        Consumer<ClickInfo> a = actions.get(ci.slot());
        if (a != null) {
            if (plugin.getConfig().getBoolean("gui.sounds", true)) {
                try { viewer.playSound(viewer.getLocation(), "ui.button.click", 0.4f, 1.4f); } catch (Throwable ignored) {}
            }
            a.accept(ci);
        }
    }

    /** Clicks in the player's own inventory while this menu is open. */
    public void handleBottom(ClickInfo ci) {}

    public void onClose() { open = false; }

    public boolean allowsDrag() { return false; }

    /**
     * Menus that hold real items (the vault) take over a click here. Return true when the menu handled the event
     * completely (including cancelling it); false = default behaviour (everything cancelled, buttons only).
     */
    public boolean handleRaw(org.bukkit.event.inventory.InventoryClickEvent e) { return false; }

    /** Only called when allowsDrag() is true. */
    public void handleDrag(org.bukkit.event.inventory.InventoryDragEvent e) { e.setCancelled(true); }

    @Override
    public Inventory getInventory() { return inv; }
}
