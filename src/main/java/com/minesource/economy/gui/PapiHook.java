package com.minesource.economy.gui;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

/** PlaceholderAPI is optional: its classes are only touched when the plugin is present. */
final class PapiHook {
    private PapiHook() {}

    static String apply(Player p, String s) {
        if (s == null || p == null || s.indexOf('%') < 0) return s;
        if (!Bukkit.getPluginManager().isPluginEnabled("PlaceholderAPI")) return s;
        try {
            return me.clip.placeholderapi.PlaceholderAPI.setPlaceholders(p, s);
        } catch (Throwable t) {
            return s;
        }
    }
}
