package com.economycore.api;

import com.economycore.core.EconomyCore;
import com.economycore.core.Tasks;
import java.util.logging.Level;
import org.bukkit.Bukkit;

/** Registers the PlaceholderAPI expansion only when PlaceholderAPI is installed. */
public final class Placeholders {
    private Placeholders() {}

    public static void tryRegister(EconomyCore pl) {
        if (!pl.getConfig().getBoolean("placeholders.enabled", true)) return;
        if (Bukkit.getPluginManager().getPlugin("PlaceholderAPI") == null) return;
        try {
            PlaceholderData data = new PlaceholderData(pl);
            data.refresh();
            long sec = Math.max(5, pl.getConfig().getLong("placeholders.refresh-seconds", 30));
            pl.track(Tasks.timer(sec * 20L, sec * 20L, data::refresh));
            boolean current = new PapiExpansion(pl, data, "sourceeconomy").register();
            boolean legacy = new PapiExpansion(pl, data, "economycore").register();
            if (!current) pl.getLogger().warning("No se pudo registrar la expansión PlaceholderAPI sourceeconomy.");
            if (!legacy) pl.getLogger().warning("No se pudo registrar la expansión heredada economycore.");
            if (current || legacy) pl.getLogger().info("PlaceholderAPI: expansiones Source Economy sourceeconomy_* y compatibilidad economycore_* procesadas.");
        } catch (Throwable t) {
            pl.getLogger().log(Level.WARNING, "No se pudo registrar PlaceholderAPI", t);
        }
    }
}
