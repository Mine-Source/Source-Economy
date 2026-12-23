package com.minesource.economy.core;

import java.util.Properties;

/** MariaDB JDBC connection provider. Kept unavailable until MariaDB migrations are complete. */
final class MariaDBStorageBackend extends RemoteJdbcStorageBackend {
    MariaDBStorageBackend(ClassLoader loader, String host, int port, String database,
                          String username, String password, boolean tls) throws Exception {
        super(loader, "org.mariadb.jdbc.Driver",
                url(host, port, database, tls), username, password, tls);
    }

    private static String url(String host, int port, String database, boolean tls) {
        validateEndpoint(host, port, database);
        return "jdbc:mariadb://" + host + ":" + port + "/" + database
                + "?useUnicode=true&characterEncoding=UTF-8&serverTimezone=UTC"
                + "&sslMode=" + (tls ? "verify-full" : "disable")
                + "&connectTimeout=5000&socketTimeout=10000&tcpKeepAlive=true";
    }

    private static void validateEndpoint(String host, int port, String database) {
        if (host == null || !host.matches("(?:[A-Za-z0-9._-]{1,253}|\\\\[[0-9A-Fa-f:.]{2,45}\\\\])"))
            throw new IllegalArgumentException("Invalid MariaDB host");
        if (port < 1 || port > 65535) throw new IllegalArgumentException("Invalid MariaDB port");
        if (database == null || !database.matches("[A-Za-z0-9_$-]{1,64}"))
            throw new IllegalArgumentException("Invalid MariaDB database name");
    }

    @Override String id() { return "mariadb"; }
    @Override SqlDialect dialect() { return SqlDialect.MARIADB; }
    @Override void configureTls(Properties properties, boolean tls) {
        properties.setProperty("sslMode", tls ? "verify-full" : "disable");
        properties.setProperty("connectTimeout", "5000");
        properties.setProperty("socketTimeout", "10000");
        properties.setProperty("tcpKeepAlive", "true");
    }
}
