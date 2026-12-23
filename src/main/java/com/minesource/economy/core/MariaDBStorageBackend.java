package com.minesource.economy.core;

import java.util.Properties;

/** MariaDB JDBC connection provider. Kept unavailable until MariaDB migrations are complete. */
final class MariaDBStorageBackend extends RemoteJdbcStorageBackend {
    MariaDBStorageBackend(ClassLoader loader, String host, int port, String database,
                          String username, String password, boolean tls) throws Exception {
        super(loader, "org.mariadb.jdbc.Driver",
                "jdbc:mariadb://" + host + ":" + port + "/" + database
                        + "?useUnicode=true&characterEncoding=UTF-8&serverTimezone=UTC&sslMode="
                        + (tls ? "verify-full" : "disable"),
                username, password, tls);
    }
    @Override String id() { return "mariadb"; }
    @Override SqlDialect dialect() { return SqlDialect.MARIADB; }
    @Override void configureTls(Properties properties, boolean tls) {
        properties.setProperty("sslMode", tls ? "verify-full" : "disable");
    }
}
