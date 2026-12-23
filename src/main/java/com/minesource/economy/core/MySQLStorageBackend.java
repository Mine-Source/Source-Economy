package com.minesource.economy.core;

import java.util.Properties;

/** MySQL JDBC connection provider. Kept unavailable until MySQL migrations are complete. */
final class MySQLStorageBackend extends RemoteJdbcStorageBackend {
    MySQLStorageBackend(ClassLoader loader, String host, int port, String database,
                        String username, String password, boolean tls) throws Exception {
        super(loader, "com.mysql.cj.jdbc.Driver",
                "jdbc:mysql://" + host + ":" + port + "/" + database
                        + "?useUnicode=true&characterEncoding=UTF-8&serverTimezone=UTC&sslMode="
                        + (tls ? "VERIFY_IDENTITY" : "DISABLED"),
                username, password, tls);
    }
    @Override String id() { return "mysql"; }
    @Override SqlDialect dialect() { return SqlDialect.MYSQL; }
    @Override void configureTls(Properties properties, boolean tls) {
        properties.setProperty("sslMode", tls ? "VERIFY_IDENTITY" : "DISABLED");
    }
}
