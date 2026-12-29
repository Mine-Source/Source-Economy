package com.minesource.economy.api;

import com.minesource.economy.core.SourceEconomyPlugin;
import com.minesource.economy.core.Tasks;
import java.util.logging.Level;
import org.bukkit.Bukkit;

/** Registers the PlaceholderAPI expansion only when PlaceholderAPI is installed. */
public final class Placeholders {
    private Placeholders() {}

    public static void tryRegister(SourceEconomyPlugin pl) {
        if (!pl.getConfig().getBoolean("placeholders.enabled", true)) return;
        if (Bukkit.getPluginManager().getPlugin("PlaceholderAPI") == null) return;
        try {
            PlaceholderData data = new PlaceholderData(pl);
            data.refresh();
            long sec = Math.max(5, pl.getConfig().getLong("placeholders.refresh-seconds", 30));
            pl.track(Tasks.timer(sec * 20L, sec * 20L, data::refresh));
            boolean registered = new PapiExpansion(pl, data).register();
            if (!registered) pl.getLogger().warning("No se pudo registrar la expansión PlaceholderAPI sourceeconomy.");
            else pl.getLogger().info("PlaceholderAPI: expansión Source Economy sourceeconomy registrada.");
        } catch (Throwable t) {
            pl.getLogger().log(Level.WARNING, "No se pudo registrar PlaceholderAPI", t);
        }
    }
}
