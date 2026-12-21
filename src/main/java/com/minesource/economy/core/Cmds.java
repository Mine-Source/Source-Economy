package com.minesource.economy.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

/** Lambda-based command registration. */
public final class Cmds {
    private Cmds() {}

    public static void register(SourceEconomyPlugin pl, String name, String permission, boolean playerOnly,
                                BiConsumer<CommandSender, String[]> fn, BiFunction<CommandSender, String[], List<String>> tab) {
        PluginCommand c = pl.getCommand(name);
        if (c == null) { pl.getLogger().severe("Command '" + name + "' is missing from plugin.yml; feature command was not registered."); return; }
        c.setExecutor((CommandSender s, Command cmd, String label, String[] args) -> {
            if (permission != null && !s.hasPermission(permission)) { Msg.send(s, "no-permission"); return true; }
            if (playerOnly && !(s instanceof Player)) { Msg.send(s, "players-only"); return true; }
            try { fn.accept(s, args); } catch (Exception e) { Msg.error(s, e); }
            return true;
        });
        c.setTabCompleter((CommandSender s, Command cmd, String alias, String[] args) -> {
            if (permission != null && !s.hasPermission(permission)) return Collections.emptyList();
            if (playerOnly && !(s instanceof Player)) return Collections.emptyList();
            List<String> r = tab == null ? null : tab.apply(s, args);
            return r == null ? Collections.emptyList() : r;
        });
    }

    public static void register(SourceEconomyPlugin pl, String name, String permission, boolean playerOnly, BiConsumer<CommandSender, String[]> fn) {
        register(pl, name, permission, playerOnly, fn, null);
    }

    /**
     * Reports command roots and aliases shared with other installed plugins.
     * Bukkit keeps namespaced fallbacks, so collisions are warnings rather than silent overrides.
     */
    public static void logConflicts(SourceEconomyPlugin pl) {
        java.util.Set<String> own = new java.util.TreeSet<>();
        for (var entry : pl.getDescription().getCommands().entrySet()) {
            own.add(entry.getKey().toLowerCase(java.util.Locale.ROOT));
            Object aliases = entry.getValue().get("aliases");
            if (aliases instanceof Iterable<?> values) {
                for (Object alias : values) if (alias != null) own.add(alias.toString().toLowerCase(java.util.Locale.ROOT));
            }
        }
        for (Plugin other : pl.getServer().getPluginManager().getPlugins()) {
            if (other == pl) continue;
            var commands = other.getDescription().getCommands();
            if (commands == null || commands.isEmpty()) continue;
            java.util.Set<String> collisions = new java.util.TreeSet<>();
            for (var entry : commands.entrySet()) {
                String name = entry.getKey().toLowerCase(java.util.Locale.ROOT);
                if (own.contains(name)) collisions.add(name);
                Object aliases = entry.getValue().get("aliases");
                if (aliases instanceof Iterable<?> values) {
                    for (Object alias : values) {
                        if (alias == null) continue;
                        String value = alias.toString().toLowerCase(java.util.Locale.ROOT);
                        if (own.contains(value)) collisions.add(value);
                    }
                }
            }
            if (!collisions.isEmpty()) {
                pl.getLogger().warning("Command aliases shared with " + other.getName() + ": "
                        + collisions.stream().map(name -> "/" + name).collect(java.util.stream.Collectors.joining(", "))
                        + ". Use /" + pl.getName().toLowerCase(java.util.Locale.ROOT) + ":<command> when a conflict occurs.");
            }
        }
    }

    public static void disabled(SourceEconomyPlugin pl, String name) {
        PluginCommand c = pl.getCommand(name);
        if (c != null) {
            c.setExecutor((CommandExecutor) (s, cmd, l, a) -> { Msg.send(s, "module-disabled"); return true; });
            c.setTabCompleter(null);
        }
    }

    public static List<String> filter(List<String> opts, String prefix) {
        List<String> out = new ArrayList<>();
        String p = prefix == null ? "" : prefix.toLowerCase();
        for (String o : opts) if (o.toLowerCase().startsWith(p)) out.add(o);
        return out;
    }

    public static List<String> players(String prefix) {
        List<String> n = new ArrayList<>();
        for (Player p : org.bukkit.Bukkit.getOnlinePlayers()) n.add(p.getName());
        return filter(n, prefix);
    }

    public static Player player(CommandSender s) { return (Player) s; }
}
