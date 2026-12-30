package com.minesource.economy.core;

import static org.junit.jupiter.api.Assertions.*;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Assumptions;

/** Exercises the exact strict-TLS backend modes against disposable TLS-required servers. */
final class RemoteSqlTlsIntegrationTest {
    private static final String PASSWORD = "source-economy-tls-ci";

    @Test
    void mysqlVerifiesCertificateChainAndEndpointIdentity() throws Exception {
        verify("mysql", "MYSQL_TLS_PORT", "source_economy_mysql", "com.mysql.cj.jdbc.Driver");
    }

    @Test
    void mariaDbVerifiesCertificateChainAndEndpointIdentity() throws Exception {
        verify("mariadb", "MARIADB_TLS_PORT", "source_economy_mariadb", "org.mariadb.jdbc.Driver");
    }

    private static void verify(String provider, String portKey, String database, String driver) throws Exception {
        int port = Integer.parseInt(System.getenv().getOrDefault(portKey, "0"));
        Assumptions.assumeTrue(port > 0, portKey + " is only configured by the dedicated TLS CI harness");
        boolean expectUntrusted = Boolean.getBoolean("sourceeconomy.tls.expectUntrusted");
        Class.forName(driver);

        StorageBackend trusted = backend(provider, "127.0.0.1", port, database, true);
        if (expectUntrusted) {
            assertThrows(SQLException.class, () -> trusted.connect(trusted.jdbcUrl(null)),
                    provider + " must reject a certificate signed by an untrusted CA");
            return;
        }

        try (Connection connection = trusted.connect(trusted.jdbcUrl(null));
             Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery("SHOW STATUS LIKE 'Ssl_cipher'")) {
            assertTrue(result.next(), provider + " must expose the negotiated TLS cipher");
            assertNotNull(result.getString(2));
            assertFalse(result.getString(2).isBlank(), provider + " connection must be encrypted");
        }

        StorageBackend wrongHost = backend(provider, "localhost", port, database, true);
        assertThrows(SQLException.class, () -> wrongHost.connect(wrongHost.jdbcUrl(null)),
                provider + " must reject a trusted certificate whose SAN does not match localhost");

        StorageBackend plaintext = backend(provider, "127.0.0.1", port, database, false);
        assertThrows(SQLException.class, () -> plaintext.connect(plaintext.jdbcUrl(null)),
                provider + " server requires TLS and must reject plaintext connections");
    }

    private static StorageBackend backend(String provider, String host, int port, String database, boolean tls)
            throws Exception {
        ClassLoader loader = RemoteSqlTlsIntegrationTest.class.getClassLoader();
        return "mysql".equals(provider)
                ? new MySQLStorageBackend(loader, host, port, database, "source_economy_app", PASSWORD, tls)
                : new MariaDBStorageBackend(loader, host, port, database, "source_economy_app", PASSWORD, tls);
    }
}
