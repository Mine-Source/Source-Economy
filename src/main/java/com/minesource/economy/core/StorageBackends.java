package com.minesource.economy.core;

/** Selects only backends whose complete schema and SQL dialect are implemented. */
final class StorageBackends {
    private StorageBackends() {}

    static StorageBackend create(SourceEconomyPlugin plugin) throws Exception {
        String configured = plugin.getConfig().getString("database.provider", "sqlite");
        String provider = configured == null ? "sqlite" : configured.trim().toLowerCase(java.util.Locale.ROOT);
        if (!"sqlite".equals(provider)) {
            throw new IllegalStateException("Database provider '" + provider + "' is not enabled. "
                    + "Only SQLite is currently supported; MySQL/MariaDB/PostgreSQL require dialect-aware "
                    + "migrations and have intentionally not been activated.");
        }
        StorageBackend backend = new SQLiteStorageBackend(StorageBackends.class.getClassLoader());
        if (plugin.getConfig().getBoolean("database.cluster.enabled", false)) {
            String serverId = plugin.getConfig().getString("database.cluster.server-id", "");
            if (serverId == null || !serverId.matches("[A-Za-z0-9_.:-]{1,128}")) {
                throw new IllegalStateException("database.cluster.server-id must be a unique stable id when clustering is enabled.");
            }
            if (!backend.supportsSharedTransactions()) {
                throw new IllegalStateException("Cluster mode requires a shared transactional SQL backend. "
                        + "SQLite is local to one server and must never be shared between Minecraft instances.");
            }
        }
        return backend;
    }
}
