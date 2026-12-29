package com.minesource.economy.gui;

import com.minesource.economy.core.Chat;
import com.minesource.economy.core.SourceEconomyPlugin;
import com.minesource.economy.core.Module;
import com.minesource.economy.core.Msg;
import java.util.List;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

/** DeluxeMenus-style click actions: [player] [console] [message] [open] [menu] [back] [close] [refresh] [sound]. */
final class MenuActions {
    private MenuActions() {}

    private static final int MAX_ACTIONS = 20;

    static void run(SourceEconomyPlugin pl, Player p, List<String> actions, Menu menu) {
        int n = 0;
        for (String raw : actions) {
            if (raw == null || raw.isBlank()) continue;
            if (++n > MAX_ACTIONS) { MenuCfg.warnOnce("max-actions", "más de " + MAX_ACTIONS + " acciones en un clic: se ignoran las demás"); return; }
            String a = raw.trim();
            String tag = "";
            if (a.startsWith("[")) {
                int e = a.indexOf(']');
                if (e > 0) { tag = a.substring(1, e).trim().toLowerCase(); a = a.substring(e + 1).trim(); }
            }
            String arg = MenuCfg.plain(p, a);
            try {
                switch (tag) {
                    case "player" -> { if (!arg.isEmpty()) p.performCommand(arg.startsWith("/") ? arg.substring(1) : arg); }
                    case "console" -> { if (!p.hasPermission("sourceeconomy.admin")) { Msg.send(p, "no-permission"); break; } if (!arg.isEmpty()) Bukkit.dispatchCommand(Bukkit.getConsoleSender(), arg.startsWith("/") ? arg.substring(1) : arg); }
                    case "message" -> {
                        if (Chat.isRich(arg) && Chat.send(p, "", arg, new Object[0])) break;
                        p.sendMessage(Msg.color(arg));
                    }
                    case "close" -> p.closeInventory();
                    case "back" -> { if (menu.parent != null) menu.parent.run(); else p.closeInventory(); }
                    case "refresh" -> menu.refresh();
                    case "sound" -> {
                        String[] s = arg.split("[ ,]+");
                        float vol = s.length > 1 ? parse(s[1], 1f) : 1f;
                        float pit = s.length > 2 ? parse(s[2], 1f) : 1f;
                        p.playSound(p.getLocation(), s[0].toLowerCase().replace('_', '.'), vol, pit);
                    }
                    case "open" -> {
                        Module m = pl.module(arg.toLowerCase());
                        if (m == null) { Msg.send(p, "module-disabled"); break; }
                        if (!p.hasPermission(m.permission())) { Msg.send(p, "no-permission"); break; }
                        m.open(p, menu::open);
                    }
                    case "menu" -> { if (!CustomMenu.open(pl, p, arg, menu::open)) Msg.send(p, "menu-not-found", arg); }
                    default -> MenuCfg.warnOnce("tag:" + tag, "acción desconocida '[" + tag + "]' (válidas: player, console, message, open, menu, back, close, refresh, sound)");
                }
            } catch (Exception | LinkageError t) {
                MenuCfg.warnOnce("act:" + raw, "la acción '" + raw + "' falló: " + t);
            }
        }
    }

    private static float parse(String s, float d) {
        try { return Math.max(0f, Math.min(4f, Float.parseFloat(s))); } catch (NumberFormatException e) { return d; }
    }
}
