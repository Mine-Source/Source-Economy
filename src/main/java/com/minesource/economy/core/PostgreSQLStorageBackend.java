package com.minesource.economy.core;

import java.util.Properties;

/** PostgreSQL JDBC connection provider. Kept unavailable until PostgreSQL migrations are complete. */
final class PostgreSQLStorageBackend extends RemoteJdbcStorageBackend {
    PostgreSQLStorageBackend(ClassLoader loader, String host, int port, String database,
                             String username, String password, boolean tls) throws Exception {
        super(loader, "org.postgresql.Driver",
                url(host, port, database, tls), username, password, tls);
    }

    private static String url(String host, int port, String database, boolean tls) {
        validateEndpoint(host, port, database);
        return "jdbc:postgresql://" + host + ":" + port + "/" + database
                + "?sslmode=" + (tls ? "verify-full" : "disable")
                + "&connectTimeout=5&socketTimeout=10&tcpKeepAlive=true";
    }

    private static void validateEndpoint(String host, int port, String database) {
        if (host == null || !host.matches("(?:[A-Za-z0-9._-]{1,253}|\\[[0-9A-Fa-f:.]{2,45}\\])"))
            throw new IllegalArgumentException("Invalid PostgreSQL host");
        if (port < 1 || port > 65535) throw new IllegalArgumentException("Invalid PostgreSQL port");
        if (database == null || !database.matches("[A-Za-z0-9_$-]{1,63}"))
            throw new IllegalArgumentException("Invalid PostgreSQL database name");
    }

    @Override public String id() { return "postgresql"; }
    @Override public SqlDialect dialect() { return SqlDialect.POSTGRESQL; }
    @Override void configureTls(Properties properties, boolean tls) {
        properties.setProperty("sslmode", tls ? "verify-full" : "disable");
        properties.setProperty("connectTimeout", "5");
        properties.setProperty("socketTimeout", "10");
        properties.setProperty("tcpKeepAlive", "true");
    }
}
