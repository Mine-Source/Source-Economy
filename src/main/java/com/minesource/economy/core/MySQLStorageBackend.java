package com.minesource.economy.core;

import java.util.Properties;

/** MySQL JDBC connection provider. Kept unavailable until MySQL migrations are complete. */
final class MySQLStorageBackend extends RemoteJdbcStorageBackend {
    MySQLStorageBackend(ClassLoader loader, String host, int port, String database,
                        String username, String password, boolean tls) throws Exception {
        super(loader, "com.mysql.cj.jdbc.Driver",
                url(host, port, database, tls), username, password, tls);
    }

    private static String url(String host, int port, String database, boolean tls) {
        validateEndpoint(host, port, database);
        return "jdbc:mysql://" + host + ":" + port + "/" + database
                + "?useUnicode=true&characterEncoding=UTF-8&serverTimezone=UTC"
                + "&sslMode=" + (tls ? "VERIFY_IDENTITY" : "DISABLED")
                + "&connectTimeout=5000&socketTimeout=10000&tcpKeepAlive=true"
                + "&allowPublicKeyRetrieval=false";
    }

    private static void validateEndpoint(String host, int port, String database) {
        if (host == null || !host.matches("(?:[A-Za-z0-9._-]{1,253}|\\\\[[0-9A-Fa-f:.]{2,45}\\\\])"))
            throw new IllegalArgumentException("Invalid MySQL host");
        if (port < 1 || port > 65535) throw new IllegalArgumentException("Invalid MySQL port");
        if (database == null || !database.matches("[A-Za-z0-9_$-]{1,64}"))
            throw new IllegalArgumentException("Invalid MySQL database name");
    }

    @Override String id() { return "mysql"; }
    @Override SqlDialect dialect() { return SqlDialect.MYSQL; }
    @Override void configureTls(Properties properties, boolean tls) {
        properties.setProperty("sslMode", tls ? "VERIFY_IDENTITY" : "DISABLED");
        properties.setProperty("connectTimeout", "5000");
        properties.setProperty("socketTimeout", "10000");
        properties.setProperty("tcpKeepAlive", "true");
    }
}
