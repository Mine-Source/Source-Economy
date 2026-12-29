package com.minesource.economy.gui;

import com.minesource.economy.core.SourceEconomyPlugin;
import com.minesource.economy.core.Msg;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.bukkit.Material;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

/** A menu defined entirely in menus.yml (section "custom"). Open with /eco menu <id> or the [menu] action. */
public final class CustomMenu extends Menu {
    private final ConfigurationSection def;

    private CustomMenu(SourceEconomyPlugin pl, Player p, String id, ConfigurationSection def, String title, int rows, Runnable back) {
        super(pl, p, title, rows, "custom:" + id);
        this.def = def;
        this.parent = back;
    }

    /** @return false when no custom menu has that id. */
    public static boolean open(SourceEconomyPlugin pl, Player p, String id, Runnable back) {
        ConfigurationSection s = MenuCfg.custom(id);
        if (s == null || !s.getBoolean("enabled", true)) return false;
        String perm = s.getString("permission", "");
        if (!perm.isBlank() && !p.hasPermission(perm)) { Msg.send(p, "no-permission"); return true; }
        int rows = Math.max(1, Math.min(6, s.getInt("rows", 3)));
        String title = MenuCfg.plain(p, s.getString("title", "&6" + id));
        List<String> oc = s.getStringList("open-commands");
        CustomMenu m = new CustomMenu(pl, p, id.toLowerCase(Locale.ROOT), s, title, rows, back);
        if (!oc.isEmpty()) MenuActions.run(pl, p, oc, m);
        m.open();
        return true;
    }

    @Override
    protected void render() {
        ConfigurationSection items = def.getConfigurationSection("items");
        java.util.Set<Integer> used = new java.util.HashSet<>();
        if (items != null) {
            for (String key : items.getKeys(false)) {
                ConfigurationSection it = items.getConfigurationSection(key);
                if (it == null) continue;
                String vp = it.getString("view-permission", "");
                if (!vp.isBlank() && !viewer.hasPermission(vp)) continue;
                ItemStack stack = build(it);
                java.util.function.Consumer<ClickInfo> act = ci -> click(it, ci);
                for (int s : MenuCfg.slots(it, -1, inv.getSize())) {
                    if (s < 0) { MenuCfg.warnOnce("noslot:" + it.getCurrentPath(), "el ítem '" + it.getCurrentPath() + "' no tiene 'slot'"); continue; }
                    put(s, stack, act);
                    used.add(s);
                }
            }
        }
        if (def.getBoolean("nav-button", true)) {
            int ns = navSlot();
            if (!used.contains(ns)) nav(ns);
        }
        ItemStack f = MenuCfg.filler(def, Items.filler(), false);
        if (f != null) fillEmpty(f);
    }

    private ItemStack build(ConfigurationSection it) {
        Material m = MenuCfg.material(it.getString("material", "STONE"), it.getCurrentPath());
        if (m == null) m = Material.STONE;
        ItemStack base;
        if (m == Material.PLAYER_HEAD && it.getBoolean("own-head", false)) base = Items.head(viewer, " ");
        else base = new ItemStack(m);
        ItemMeta meta = base.getItemMeta();
        if (meta != null) {
            meta.setDisplayName("§r" + MenuCfg.text(viewer, it.getString("name", " ")));
            meta.addItemFlags(org.bukkit.inventory.ItemFlag.values());
            base.setItemMeta(meta);
        }
        return MenuCfg.restyle(viewer, base, it);
    }

    private void click(ConfigurationSection it, ClickInfo ci) {
        String key = ci.shift() ? (ci.right() ? "shift-right-click" : "shift-left-click")
                : ci.middle() ? "middle-click" : ci.right() ? "right-click" : "left-click";
        List<String> acts = it.isList(key) ? it.getStringList(key) : new ArrayList<>(it.getStringList("click"));
        if (!acts.isEmpty()) MenuActions.run(plugin, viewer, acts, this);
    }
}
