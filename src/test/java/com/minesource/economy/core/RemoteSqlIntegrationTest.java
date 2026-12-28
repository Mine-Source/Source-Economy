package com.minesource.economy.core;

import static org.junit.jupiter.api.Assertions.*;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.UUID;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/** Runs against disposable MySQL/MariaDB service containers in the release-gate workflow. */
final class RemoteSqlIntegrationTest {
    @Test
    void mysql817FreshMigrationIsRepeatableAndEnforcesItemOperationConstraints() throws Exception {
        verifyRemoteDatabase("MYSQL_JDBC_URL", "MYSQL_USER", "MYSQL_PASSWORD",
                "com.mysql.cj.jdbc.Driver", SqlDialect.MYSQL);
    }

    @Test
    void mariadb108FreshMigrationIsRepeatableAndEnforcesItemOperationConstraints() throws Exception {
        verifyRemoteDatabase("MARIADB_JDBC_URL", "MARIADB_USER", "MARIADB_PASSWORD",
                "org.mariadb.jdbc.Driver", SqlDialect.MARIADB);
    }

    private static void verifyRemoteDatabase(String urlKey, String userKey, String passwordKey,
                                             String driver, SqlDialect dialect) throws Exception {
        String url = System.getenv(urlKey);
        Assumptions.assumeTrue(url != null && !url.isBlank(), urlKey + " is not configured");
        Class.forName(driver);
        String username = System.getenv().getOrDefault(userKey, "root");
        String password = System.getenv().getOrDefault(passwordKey, "");
        UUID owner = UUID.randomUUID();
        String operationId = "ci-" + UUID.randomUUID();
        String deliveryKey = "ci-" + UUID.randomUUID();

        try (Connection connection = DriverManager.getConnection(url, username, password)) {
            assertTrue(connection.getAutoCommit(), "Remote migrations require auto-commit mode");
            Migrations.run(null, connection, dialect);
            assertEquals(Migrations.currentVersion(), schemaVersion(connection));
            Migrations.run(null, connection, dialect);
            assertEquals(Migrations.currentVersion(), schemaVersion(connection));

            try (PreparedStatement invalid = connection.prepareStatement(
                    "INSERT INTO item_operations(operation_id,owner,payload_hash,amount,baseline,source,state,created) "
                            + "VALUES(?,?,?,2,0,'ci','REFUNDED',?)")) {
                invalid.setString(1, operationId + "-invalid");
                invalid.setString(2, owner.toString());
                invalid.setString(3, "0".repeat(64));
                invalid.setLong(4, System.currentTimeMillis());
                assertThrows(SQLException.class, invalid::executeUpdate,
                        "Remote database must reject a refund receipt with an impossible baseline");
            }

            try (PreparedStatement valid = connection.prepareStatement(
                    "INSERT INTO item_operations(operation_id,owner,payload_hash,amount,baseline,source,state,created) "
                            + "VALUES(?,?,?,2,2,'ci','REFUNDED',?)")) {
                valid.setString(1, operationId);
                valid.setString(2, owner.toString());
                valid.setString(3, "1".repeat(64));
                valid.setLong(4, System.currentTimeMillis());
                assertEquals(1, valid.executeUpdate());
            }

            try (PreparedStatement receipt = connection.prepareStatement(
                    "INSERT INTO mailbox_receipts(operation_id,owner,payload_hash,amount,source,created) VALUES(?,?,?,?,?,?)")) {
                receipt.setString(1, deliveryKey);
                receipt.setString(2, owner.toString());
                receipt.setString(3, "2".repeat(64));
                receipt.setInt(4, 2);
                receipt.setString(5, "ci-remote-sql");
                receipt.setLong(6, System.currentTimeMillis());
                assertEquals(1, receipt.executeUpdate());
            }
            try (PreparedStatement pending = connection.prepareStatement(
                    "INSERT INTO pending_items(owner,item_data,amount,source,ts,delivery_key) VALUES(?,?,?,?,?,?)")) {
                pending.setString(1, owner.toString());
                pending.setString(2, "ci-item-payload");
                pending.setInt(3, 2);
                pending.setString(4, "ci-remote-sql");
                pending.setLong(5, System.currentTimeMillis());
                pending.setString(6, deliveryKey);
                assertEquals(1, pending.executeUpdate());
            }
            try (PreparedStatement query = connection.prepareStatement(
                    "SELECT amount FROM pending_items WHERE delivery_key=?")) {
                query.setString(1, deliveryKey);
                try (ResultSet result = query.executeQuery()) {
                    assertTrue(result.next());
                    assertEquals(2, result.getInt(1));
                    assertFalse(result.next());
                }
            }
        }
    }

    private static int schemaVersion(Connection connection) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT value FROM meta WHERE `key`='schema_version'");
             ResultSet result = query.executeQuery()) {
            assertTrue(result.next());
            return Integer.parseInt(result.getString(1));
        }
    }
}
