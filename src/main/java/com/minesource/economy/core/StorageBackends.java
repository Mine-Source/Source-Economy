package com.minesource.economy.core;

/** Selects only backends whose complete schema and SQL dialect are implemented. */
final class StorageBackends {
    private StorageBackends() {}

    static StorageBackend create(SourceEconomyPlugin plugin) throws Exception {
        String configured = plugin.getConfig().getString("database.provider", "sqlite");
        String provider = configured == null ? "sqlite" : configured.trim().toLowerCase(java.util.Locale.ROOT);
        ClassLoader loader = StorageBackends.class.getClassLoader();
        StorageBackend backend;
        if ("sqlite".equals(provider)) {
            backend = new SQLiteStorageBackend(loader);
        } else if ("mysql".equals(provider) || "mariadb".equals(provider)) {
            String host = plugin.getConfig().getString("database.remote.host", "127.0.0.1");
            int port = plugin.getConfig().getInt("database.remote.port", 3306);
            String database = plugin.getConfig().getString("database.remote.database", "source_economy");
            String username = plugin.getConfig().getString("database.remote.username", "source_economy");
            String password = plugin.getConfig().getString("database.remote.password", "");
            boolean tls = plugin.getConfig().getBoolean("database.remote.tls", true);
            if (password == null) password = "";
            backend = "mysql".equals(provider)
                    ? new MySQLStorageBackend(loader, host, port, database, username, password, tls)
                    : new MariaDBStorageBackend(loader, host, port, database, username, password, tls);
        } else {
            throw new IllegalStateException("Unsupported database provider '" + provider
                    + "'. PostgreSQL is not enabled; supported providers are sqlite, mysql and mariadb.");
        }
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
