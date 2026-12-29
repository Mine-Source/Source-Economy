package com.minesource.economy.gui;

import com.minesource.economy.core.SourceEconomyPlugin;
import com.minesource.economy.core.Ledger;
import com.minesource.economy.core.Money;
import com.minesource.economy.core.Msg;
import com.minesource.economy.core.Tasks;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import org.bukkit.Material;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

/**
 * menus.yml: lets admins change the title, size, filler and every button (position, material, name, lore, commands)
 * of any built-in menu, and define completely custom menus. Menus are identified by an automatic id such as
 * "bank-account" (class + method that opens them); every id is written to menus.yml the first time it is opened.
 * Poka-Yoke rules: a broken YAML never overwrites the file and keeps the last good config; invalid values are
 * ignored with one warning; recorded defaults are informational and never act as overrides.
 */
public final class MenuCfg {
    private MenuCfg() {}

    private static SourceEconomyPlugin plugin;
    private static File file;
    private static volatile YamlConfiguration cfg = new YamlConfiguration();
    private static volatile boolean broken;
    private static volatile boolean saveQueued;
    private static final Set<String> SEEN = ConcurrentHashMap.newKeySet();
    private static final Set<String> WARNED = ConcurrentHashMap.newKeySet();
    private static final Object LOCK = new Object();

    public static void load(SourceEconomyPlugin pl) {
        plugin = pl;
        file = new File(pl.getDataFolder(), "menus.yml");
        if (!file.exists()) {
            try { pl.saveResource("menus.yml", false); } catch (Exception e) { pl.getLogger().warning("No se pudo crear menus.yml: " + e.getMessage()); }
        }
        YamlConfiguration fresh = new YamlConfiguration();
        try {
            fresh.load(file);
            cfg = fresh;
            broken = false;
            WARNED.clear();
        } catch (InvalidConfigurationException | java.io.IOException e) {
            broken = true;
            pl.getLogger().severe("menus.yml tiene un error y NO se aplicó (se conserva la versión anterior y no se sobrescribe el archivo): " + e.getMessage());
        }
    }

    static void warnOnce(String key, String msg) {
        if (plugin != null && WARNED.add(key)) plugin.getLogger().warning("menus.yml: " + msg);
    }

    // ------------------------------------------------------------------ ids

    /** class + method that built the menu, e.g. BankMenus.account -> "bank-account". */
    static String deriveId() {
        return StackWalker.getInstance().walk(frames -> frames
                .filter(f -> !f.getClassName().startsWith("com.minesource.economy.gui."))
                .findFirst().map(f -> {
                    String cls = f.getClassName();
                    cls = cls.substring(cls.lastIndexOf('.') + 1);
                    String[] parts = cls.split("\\$");
                    String base = parts[0].replaceAll("(Menus|Menu|Module)$", "");
                    StringBuilder sb = new StringBuilder(kebab(base.isEmpty() ? parts[0] : base));
                    for (int i = 1; i < parts.length; i++) {
                        if (parts[i].matches("\\d+")) continue;
                        sb.append('-').append(kebab(parts[i]));
                    }
                    String m = f.getMethodName();
                    if (m.startsWith("lambda$")) {
                        String[] seg = m.split("\\$");
                        m = seg.length > 1 ? seg[1] : "";
                    }
                    if (!m.isEmpty() && !m.equals("<init>")) sb.append('-').append(kebab(m));
                    return sb.toString();
                }).orElse("menu"));
    }

    private static String kebab(String s) {
        return s.replaceAll("([a-z0-9])([A-Z])", "$1-$2").toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9-]", "");
    }

    public static Set<String> knownIds() {
        Set<String> out = new TreeSet<>(SEEN);
        ConfigurationSection s = cfg.getConfigurationSection("menus");
        if (s != null) out.addAll(s.getKeys(false));
        return out;
    }

    public static Set<String> customIds() {
        ConfigurationSection s = cfg.getConfigurationSection("custom");
        return s == null ? new TreeSet<>() : new TreeSet<>(s.getKeys(false));
    }

    static ConfigurationSection custom(String id) {
        return id == null ? null : cfg.getConfigurationSection("custom." + id.toLowerCase(Locale.ROOT));
    }

    static ConfigurationSection section(String id) {
        ConfigurationSection s = cfg.getConfigurationSection("menus." + id);
        if (s != null && !s.getBoolean("enabled", true)) return null;
        return s;
    }

    // ------------------------------------------------------------------ recording (informational only)

    private static boolean record() { return !broken && cfg.getBoolean("global.record-defaults", true); }

    static void seen(String id, String title, int rows) {
        SEEN.add(id);
        if (!record()) return;
        String base = "menus." + id;
        if (!cfg.contains(base + ".default-title")) {
            cfg.set(base + ".default-title", title);
            cfg.set(base + ".default-rows", rows);
            queueSave();
        }
    }

    static void seenButton(String id, int slot, ItemStack it) {
        if (!record() || it == null) return;
        String path = "menus." + id + ".buttons." + slot + ".default";
        if (cfg.contains(path)) return;
        ItemMeta m = it.getItemMeta();
        String name = m != null && m.hasDisplayName() ? Msg.strip(m.getDisplayName()) : "";
        cfg.set(path, it.getType().name() + " | " + name);
        queueSave();
    }

    private static void queueSave() {
        if (saveQueued || broken) return;
        saveQueued = true;
        Tasks.later(100L, () -> {
            saveQueued = false;
            if (broken || file == null) return;
            final String data;
            synchronized (LOCK) { data = cfg.saveToString(); }
            Tasks.async(() -> {
                try {
                    File tmp = new File(file.getParentFile(), "menus.yml.tmp");
                    Files.writeString(tmp.toPath(), data, StandardCharsets.UTF_8);
                    Files.move(tmp.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                } catch (Exception e) {
                    if (plugin != null) plugin.getLogger().warning("No se pudo guardar menus.yml: " + e.getMessage());
                }
            });
        });
    }

    // ------------------------------------------------------------------ text helpers

    /** %player%, {player}, %balance%, %balance_<currency>% and PlaceholderAPI. Colours are NOT applied here. */
    static String plain(Player p, String s) {
        if (s == null) return "";
        if (p != null) {
            s = s.replace("%player%", p.getName()).replace("{player}", p.getName());
            if (s.contains("%balance")) {
                for (var c : plugin.currencies().all()) {
                    s = s.replace("%balance_" + c.id() + "%", Money.plain(c.id(), Ledger.cached(p.getUniqueId(), c.id())));
                }
                String d = plugin.currencies().defId();
                s = s.replace("%balance%", Money.plain(d, Ledger.cached(p.getUniqueId(), d)));
            }
            s = PapiHook.apply(p, s);
        }
        return s;
    }

    static String text(Player p, String s) { return Msg.color(plain(p, s)); }

    // ------------------------------------------------------------------ item styling

    static boolean hasOverrides(ConfigurationSection b) {
        for (String k : b.getKeys(false)) if (!k.equals("default")) return true;
        return false;
    }

    static List<Integer> slots(ConfigurationSection b, int original, int size) {
        List<Integer> out = new ArrayList<>();
        Object v = b.get("slot");
        if (v == null) { out.add(original); return out; }
        List<?> raw = v instanceof List<?> l ? l : List.of(v);
        for (Object o : raw) {
            try {
                int s = Integer.parseInt(String.valueOf(o).trim());
                if (s < 0 || s >= size) { warnOnce("slot:" + b.getCurrentPath() + ":" + s, "el slot " + s + " de '" + b.getCurrentPath() + "' está fuera del menú (0-" + (size - 1) + ")"); continue; }
                out.add(s);
            } catch (NumberFormatException e) {
                warnOnce("slotfmt:" + b.getCurrentPath(), "slot no válido en '" + b.getCurrentPath() + "': " + o);
            }
        }
        if (out.isEmpty()) out.add(original);
        return out;
    }

    static Material material(String name, String where) {
        if (name == null) return null;
        Material m = Material.matchMaterial(name.trim());
        if (m == null || m.isAir() || !m.isItem()) {
            warnOnce("mat:" + where + ":" + name, "material no válido '" + name + "' en " + where);
            return null;
        }
        return m;
    }

    static ItemStack restyle(Player p, ItemStack it, ConfigurationSection b) {
        ItemStack out = it.clone();
        Material m = material(b.getString("material"), b.getCurrentPath());
        if (m != null) out.setType(m);
        if (b.contains("amount")) out.setAmount(Math.max(1, Math.min(64, b.getInt("amount", 1))));
        ItemMeta meta = out.getItemMeta();
        if (meta != null) {
            String name = b.getString("name");
            if (name != null) meta.setDisplayName("§r" + text(p, name));
            List<String> lore;
            if (b.isList("lore")) {
                lore = new ArrayList<>();
                for (String l : b.getStringList("lore")) lore.add("§r" + text(p, l));
            } else {
                lore = meta.hasLore() && meta.getLore() != null ? new ArrayList<>(meta.getLore()) : new ArrayList<>();
            }
            List<String> pre = new ArrayList<>();
            for (String l : b.getStringList("lore-prepend")) pre.add("§r" + text(p, l));
            lore.addAll(0, pre);
            for (String l : b.getStringList("lore-append")) lore.add("§r" + text(p, l));
            meta.setLore(lore);
            if (b.contains("model-data")) {
                try { meta.setCustomModelData(b.getInt("model-data")); } catch (RuntimeException | LinkageError ignored) { /* unsupported on this version */ }
            }
            out.setItemMeta(meta);
        }
        if (b.getBoolean("glow", false)) Items.glow(out);
        return out;
    }

    static Consumer<ClickInfo> wrap(Player p, ConfigurationSection b, Consumer<ClickInfo> original, Menu menu) {
        List<String> cmds = b.getStringList("commands");
        if (cmds.isEmpty()) return original;
        boolean cancel = b.getBoolean("cancel-original", false);
        return ci -> {
            MenuActions.run(plugin, p, cmds, menu);
            if (!cancel && original != null) original.accept(ci);
        };
    }

    // ------------------------------------------------------------------ filler

    private static ItemStack fillerItem(String value) {
        if (value == null) return null;
        String v = value.trim();
        if (v.equalsIgnoreCase("none") || v.equalsIgnoreCase("air") || v.isEmpty()) return null;
        Material m = material(v, "filler");
        return m == null ? Items.filler() : Items.of(m, " ");
    }

    /** Filler for fillEmpty() calls without a colour: menu setting, then global, then the default. */
    static ItemStack filler(ConfigurationSection menu, ItemStack fallback, boolean tinted) {
        String v = menu == null ? null : menu.getString("filler");
        if (v != null) return fillerItem(v);
        if (tinted) return fallback;
        if (cfg.contains("global.filler")) return fillerItem(cfg.getString("global.filler"));
        return fallback;
    }

    static ConfigurationSection global(String name) { return cfg.getConfigurationSection("global." + name); }

    static boolean globalBool(String path, boolean def) { return cfg.getBoolean("global." + path, def); }
}
