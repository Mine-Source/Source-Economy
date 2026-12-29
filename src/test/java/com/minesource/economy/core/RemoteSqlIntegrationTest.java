package com.minesource.economy.core;

import static org.junit.jupiter.api.Assertions.*;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/** Runs against disposable MySQL/MariaDB service containers in the release-gate workflow. */
final class RemoteSqlIntegrationTest {
    @Test
    void mysql817FreshMigrationIsRepeatableAndEnforcesItemOperationConstraints() throws Exception {
        configureMysqlBinaryLogForScopedMigration();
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
            if (Boolean.parseBoolean(System.getenv().getOrDefault("REQUIRE_SCOPED_SQL_USER", "false"))) {
                assertScopedDatabaseAccount(connection);
            }
            assertStrictSession(connection);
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
            assertDuplicateOperationIsRejected(connection, operationId, owner);
            assertRollbackLeavesNoReceipt(connection, operationId + "-rollback", owner);
            assertConcurrentDuplicateIsSerialized(url, username, password,
                    operationId + "-race", owner);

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

        // A fresh physical session must be able to resume reads after the previous
        // connection has been closed (the test does not reuse a stale JDBC handle).
        try (Connection recovered = DriverManager.getConnection(url, username, password);
             PreparedStatement ping = recovered.prepareStatement("SELECT 1");
             ResultSet result = ping.executeQuery()) {
            assertTrue(result.next());
            assertEquals(1, result.getInt(1));
        }
    }



    private static void configureMysqlBinaryLogForScopedMigration() throws SQLException {
        String url = System.getenv("MYSQL_JDBC_URL");
        Assumptions.assumeTrue(url != null && !url.isBlank(), "MYSQL_JDBC_URL is not configured");
        String username = System.getenv().getOrDefault("MYSQL_ADMIN_USER", "root");
        String password = System.getenv().getOrDefault("MYSQL_ADMIN_PASSWORD", "");
        try (Connection admin = DriverManager.getConnection(url, username, password);
             Statement statement = admin.createStatement()) {
            // MySQL requires this server-level opt-in for stored function/trigger
            // creation with binary logging when the application account is not SUPER.
            statement.execute("SET GLOBAL log_bin_trust_function_creators=1");
        }
    }

    private static void assertScopedDatabaseAccount(Connection connection) throws SQLException {
        String currentUser;
        try (PreparedStatement query = connection.prepareStatement("SELECT CURRENT_USER()");
             ResultSet result = query.executeQuery()) {
            assertTrue(result.next());
            currentUser = result.getString(1);
        }
        assertNotNull(currentUser);
        assertFalse(currentUser.toLowerCase(java.util.Locale.ROOT).startsWith("root@"),
                "Remote SQL integration must run as the dedicated application account");

        boolean schemaGrant = false;
        StringBuilder observedGrants = new StringBuilder();
        try (PreparedStatement query = connection.prepareStatement("SHOW GRANTS FOR CURRENT_USER()");
             ResultSet result = query.executeQuery()) {
            while (result.next()) {
                String grant = result.getString(1).toLowerCase(java.util.Locale.ROOT).replace("`", "").replace("\\_", "_");
                observedGrants.append(grant).append("; ");
                assertFalse(grant.contains(" on *.*") && !grant.startsWith("grant usage on *.*"),
                        "Application account must not have global database privileges: " + grant);
                if (grant.contains(" on source_economy.*")) schemaGrant = true;
            }
        }
        assertTrue(schemaGrant, "Application account must have privileges scoped to the Source Economy schema; grants="
                + observedGrants);
    }

    private static void assertStrictSession(Connection connection) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT @@SESSION.sql_mode, @@SESSION.innodb_strict_mode, @@SESSION.foreign_key_checks");
             ResultSet result = query.executeQuery()) {
            assertTrue(result.next());
            String sqlMode = result.getString(1);
            assertTrue(sqlMode != null && java.util.Arrays.stream(sqlMode.split(","))
                            .map(String::trim).anyMatch(mode -> mode.equalsIgnoreCase("STRICT_TRANS_TABLES")
                                    || mode.equalsIgnoreCase("STRICT_ALL_TABLES")),
                    "Remote SQL session must enforce strict value handling");
            assertEquals(1, result.getInt(2), "InnoDB strict mode must be enabled");
            assertEquals(1, result.getInt(3), "Foreign-key enforcement must be enabled");
        }
    }

    private static void assertDuplicateOperationIsRejected(Connection connection, String operationId,
                                                           UUID owner) throws SQLException {
        try (PreparedStatement duplicate = connection.prepareStatement(
                "INSERT INTO item_operations(operation_id,owner,payload_hash,amount,baseline,source,state,created) "
                        + "VALUES(?,?,?,2,2,'ci-duplicate','REFUNDED',?)")) {
            duplicate.setString(1, operationId);
            duplicate.setString(2, owner.toString());
            duplicate.setString(3, "3".repeat(64));
            duplicate.setLong(4, System.currentTimeMillis());
            assertThrows(SQLException.class, duplicate::executeUpdate,
                    "A duplicate operation id must not create a second economic receipt");
        }
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT COUNT(*) FROM item_operations WHERE operation_id=?")) {
            query.setString(1, operationId);
            try (ResultSet result = query.executeQuery()) {
                assertTrue(result.next());
                assertEquals(1, result.getInt(1));
            }
        }
    }

    private static void assertRollbackLeavesNoReceipt(Connection connection, String operationId,
                                                      UUID owner) throws SQLException {
        connection.setAutoCommit(false);
        try {
            try (PreparedStatement insert = connection.prepareStatement(
                    "INSERT INTO item_operations(operation_id,owner,payload_hash,amount,baseline,source,state,created) "
                            + "VALUES(?,?,?,1,1,'ci-rollback','REFUNDED',?)")) {
                insert.setString(1, operationId);
                insert.setString(2, owner.toString());
                insert.setString(3, "4".repeat(64));
                insert.setLong(4, System.currentTimeMillis());
                assertEquals(1, insert.executeUpdate());
            }
            connection.rollback();
        } finally {
            connection.setAutoCommit(true);
        }
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT COUNT(*) FROM item_operations WHERE operation_id=?")) {
            query.setString(1, operationId);
            try (ResultSet result = query.executeQuery()) {
                assertTrue(result.next());
                assertEquals(0, result.getInt(1), "Rolled-back receipts must not survive a transaction abort");
            }
        }
    }

    private static void assertConcurrentDuplicateIsSerialized(String url, String username, String password,
                                                               String operationId, UUID owner) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            Future<Boolean> first = workers.submit(() ->
                    insertConcurrentOperation(url, username, password, operationId, owner, start));
            Future<Boolean> second = workers.submit(() ->
                    insertConcurrentOperation(url, username, password, operationId, owner, start));
            start.countDown();
            assertNotEquals(first.get(), second.get(),
                    "Exactly one concurrent insert may claim a unique economic operation id");
        } finally {
            workers.shutdownNow();
        }
    }

    private static boolean insertConcurrentOperation(String url, String username, String password,
                                                     String operationId, UUID owner,
                                                     CountDownLatch start) throws Exception {
        start.await();
        try (Connection connection = DriverManager.getConnection(url, username, password);
             PreparedStatement insert = connection.prepareStatement(
                     "INSERT INTO item_operations(operation_id,owner,payload_hash,amount,baseline,source,state,created) "
                             + "VALUES(?,?,?,1,1,'ci-race','REFUNDED',?)")) {
            insert.setString(1, operationId);
            insert.setString(2, owner.toString());
            insert.setString(3, "5".repeat(64));
            insert.setLong(4, System.currentTimeMillis());
            try {
                return insert.executeUpdate() == 1;
            } catch (SQLException duplicate) {
                if ("23000".equals(duplicate.getSQLState()) || duplicate.getErrorCode() == 1062) return false;
                throw duplicate;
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
