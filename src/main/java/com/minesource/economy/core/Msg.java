package com.minesource.economy.core;

import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import org.bukkit.ChatColor;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;

/** messages.yml access. Missing keys fall back to the key itself. */
public final class Msg {
    private static YamlConfiguration cfg = new YamlConfiguration();
    private static YamlConfiguration defaults = new YamlConfiguration();
    private static String prefix = "&6[Eco] &7";

    private Msg() {}

    static void load(SourceEconomyPlugin pl) {
        cfg = YamlConfiguration.loadConfiguration(new File(pl.getDataFolder(), "messages.yml"));
        try (InputStreamReader r = new InputStreamReader(pl.getResource("messages.yml"), StandardCharsets.UTF_8)) {
            defaults = YamlConfiguration.loadConfiguration(r);
        } catch (Exception ignored) {}
        prefix = cfg.getString("prefix", "&6[Eco] &7");
        com.minesource.economy.gui.Theme.enabled = pl.getConfig().getBoolean("gui.modern-colors", true);
    }

    public static String color(String s) {
        return s == null ? "" : com.minesource.economy.gui.Theme.paint(s);
    }

    public static String strip(String s) {
        return s == null ? "" : ChatColor.stripColor(color(s));
    }

    private static String template(String key) {
        if (cfg.isList(key)) return String.join("\n", cfg.getStringList(key));
        if (defaults.isList(key) && !cfg.isString(key)) return String.join("\n", defaults.getStringList(key));
        return cfg.getString(key, defaults.getString(key, key));
    }

    public static String raw(String key, Object... args) {
        String s = template(key);
        String rich = Chat.legacy(s, args);
        if (rich != null) return rich;
        for (int i = 0; i < args.length; i++) s = s.replace("{" + i + "}", String.valueOf(args[i]));
        return color(s);
    }

    public static String get(String key, Object... args) {
        return color(prefix) + raw(key, args);
    }

    public static void send(CommandSender to, String key, Object... args) {
        if (to == null) return;
        String tpl = template(key);
        String auto = to instanceof org.bukkit.entity.Player ? Clickable.autoSuffix(key) : null;
        if (auto != null) tpl = tpl + auto;
        for (String line : tpl.split("\n")) sendLine(to, line, args);
    }

    private static void sendLine(CommandSender to, String tpl, Object[] args) {
        if (Chat.isRich(tpl) && Chat.send(to, prefix, tpl, args)) return;
        if (to instanceof org.bukkit.entity.Player p && Chat.hasButtons(tpl)) {
            try { Clickable.send(p, prefix, tpl, args); return; } catch (Throwable ignored) { /* fall back to plain text */ }
        }
        String s = tpl;
        for (int i = 0; i < args.length; i++) s = s.replace("{" + i + "}", String.valueOf(args[i]));
        to.sendMessage(color(prefix) + color(s));
    }

    public static void error(CommandSender to, Throwable t) {
        t = Db.unwrap(t);
        if (t instanceof EcoException e) send(to, e.key(), e.args());
        else send(to, "internal-error");
    }
}
