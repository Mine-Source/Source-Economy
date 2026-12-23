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
        return new SQLiteStorageBackend(StorageBackends.class.getClassLoader());
    }
}
