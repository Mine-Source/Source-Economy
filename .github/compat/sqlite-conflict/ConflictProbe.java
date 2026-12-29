package com.minesource.staging.sqliteconflict;

import org.bukkit.plugin.java.JavaPlugin;

/** Loads a fake org.sqlite.JDBC before Source Economy to simulate a server-global collision. */
public final class ConflictProbe extends JavaPlugin {
    @Override
    public void onEnable() {
        try {
            Class<?> type = Class.forName("org.sqlite.JDBC", true, getClass().getClassLoader());
            if (type.getProtectionDomain().getCodeSource() == null) {
                throw new IllegalStateException("Conflict fixture has no code source");
            }
            getLogger().info("SQLITE_CONFLICT_PROBE: LOADED " + type.getProtectionDomain().getCodeSource().getLocation());
        } catch (Exception failure) {
            getLogger().severe("SQLITE_CONFLICT_PROBE: FAIL " + failure);
            throw new IllegalStateException("Could not register the deliberate SQLite classloader conflict", failure);
        }
    }
}