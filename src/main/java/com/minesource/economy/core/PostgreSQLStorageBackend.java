package com.minesource.economy.core;

import java.util.Properties;

/** PostgreSQL JDBC connection provider. Kept unavailable until PostgreSQL migrations are complete. */
final class PostgreSQLStorageBackend extends RemoteJdbcStorageBackend {
    PostgreSQLStorageBackend(ClassLoader loader, String host, int port, String database,
                             String username, String password, boolean tls) throws Exception {
        super(loader, "org.postgresql.Driver",
                "jdbc:postgresql://" + host + ":" + port + "/" + database
                        + "?sslmode=" + (tls ? "verify-full" : "disable"),
                username, password, tls);
    }
    @Override String id() { return "postgresql"; }
    @Override SqlDialect dialect() { return SqlDialect.POSTGRESQL; }
    @Override void configureTls(Properties properties, boolean tls) {
        properties.setProperty("sslmode", tls ? "verify-full" : "disable");
    }
}
