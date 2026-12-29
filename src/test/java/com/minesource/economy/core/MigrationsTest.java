package com.minesource.economy.core;

import static org.junit.jupiter.api.Assertions.*;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import org.junit.jupiter.api.Test;

final class MigrationsTest {
    @Test
    void newerSchemaVersionIsRejectedWithoutRunningMigrations() throws Exception {
        Class.forName("org.sqlite.JDBC");
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite::memory:");
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE meta(key TEXT PRIMARY KEY, value TEXT)");
            statement.execute("INSERT INTO meta(key,value) VALUES('schema_version','999')");
            assertThrows(java.sql.SQLException.class, () -> Migrations.run(null, connection));
            try (ResultSet result = statement.executeQuery("SELECT value FROM meta WHERE key='schema_version'")) {
                assertTrue(result.next());
                assertEquals("999", result.getString(1));
            }
        }
    }

    @Test
    void malformedSchemaVersionIsRejectedWithoutRunningMigrations() throws Exception {
        Class.forName("org.sqlite.JDBC");
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite::memory:");
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE meta(key TEXT PRIMARY KEY, value TEXT)");
            statement.execute("INSERT INTO meta(key,value) VALUES('schema_version','not-a-number')");
            assertThrows(java.sql.SQLException.class, () -> Migrations.run(null, connection));
        }
    }

    @Test
    void migrationRunnerIsIdempotentAfterLatestVersion() throws Exception {
        Class.forName("org.sqlite.JDBC");
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite::memory:")) {
            Migrations.run(null, connection);
            Migrations.run(null, connection);
            try (Statement statement = connection.createStatement();
                 ResultSet result = statement.executeQuery("SELECT value FROM meta WHERE key='schema_version'")) {
                assertTrue(result.next());
                assertEquals(String.valueOf(Migrations.currentVersion()), result.getString(1));
            }
        }
    }

    @Test
    void rerunningLatestSchemaPreservesExistingMailboxRows() throws Exception {
        Class.forName("org.sqlite.JDBC");
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite::memory:");
             Statement statement = connection.createStatement()) {
            Migrations.run(null, connection);
            statement.execute("INSERT INTO pending_items(owner,item_data,amount,source,ts) "
                    + "VALUES('owner','payload',3,'test',123)");

            Migrations.run(null, connection);
            try (ResultSet result = statement.executeQuery(
                    "SELECT owner,item_data,amount,source,ts FROM pending_items")) {
                assertTrue(result.next());
                assertEquals("owner", result.getString(1));
                assertEquals("payload", result.getString(2));
                assertEquals(3, result.getInt(3));
                assertEquals("test", result.getString(4));
                assertEquals(123L, result.getLong(5));
                assertFalse(result.next());
            }
            try (ResultSet result = statement.executeQuery(
                    "SELECT value FROM meta WHERE key='schema_version'")) {
                assertTrue(result.next());
                assertEquals(String.valueOf(Migrations.currentVersion()), result.getString(1));
            }
        }
    }

    @Test
    void bazaarLatestTradeIndexSupportsProductAndMonotonicIdLookups() throws Exception {
        Class.forName("org.sqlite.JDBC");
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite::memory:")) {
            Migrations.run(null, connection);
            try (Statement statement = connection.createStatement()) {
                statement.execute("INSERT INTO bazaar_trades(ts,product,buyer,seller,price,qty) "
                        + "VALUES(1,'stone','buyer','seller','2.00',1)");
                statement.execute("INSERT INTO bazaar_trades(ts,product,buyer,seller,price,qty) "
                        + "VALUES(2,'stone','buyer','seller','3.00',1)");
                try (ResultSet result = statement.executeQuery(
                        "SELECT price FROM bazaar_trades WHERE product='stone' ORDER BY id DESC LIMIT 1")) {
                    assertTrue(result.next());
                    assertEquals("3.00", result.getString(1));
                }
                try (ResultSet result = statement.executeQuery(
                        "EXPLAIN QUERY PLAN SELECT price FROM bazaar_trades "
                                + "WHERE product='stone' ORDER BY id DESC LIMIT 1")) {
                    boolean usesLatestTradeIndex = false;
                    while (result.next()) {
                        String detail = result.getString("detail");
                        if (detail != null && detail.contains("idx_bzt_product_id")) usesLatestTradeIndex = true;
                    }
                    assertTrue(usesLatestTradeIndex, "Latest-trade lookup should use the product/id index");
                }
            }
        }
    }

    @Test
    void freshDatabaseReceivesDurableMailboxSchema() throws Exception {
        Class.forName("org.sqlite.JDBC");
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite::memory:")) {
            Migrations.run(null, connection);

            try (Statement statement = connection.createStatement();
                 ResultSet result = statement.executeQuery("SELECT value FROM meta WHERE key='schema_version'")) {
                assertTrue(result.next());
                assertEquals(String.valueOf(Migrations.currentVersion()), result.getString(1));
            }

            try (Statement statement = connection.createStatement();
                 ResultSet result = statement.executeQuery("PRAGMA table_info(pending_items)")) {
                java.util.Set<String> columns = new java.util.HashSet<>();
                while (result.next()) columns.add(result.getString("name"));
                assertTrue(columns.contains("delivery_key"));
                assertTrue(columns.contains("claim_token"));
                assertTrue(columns.contains("claim_amount"));
                assertTrue(columns.contains("claim_baseline"));
                assertTrue(columns.contains("claimed_at"));
            }

            try (Statement statement = connection.createStatement();
                 ResultSet result = statement.executeQuery("SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='mailbox_receipts'")) {
                assertTrue(result.next());
                assertEquals(1, result.getInt(1));
            }
            try (Statement statement = connection.createStatement();
                 ResultSet result = statement.executeQuery("SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='item_operations'")) {
                assertTrue(result.next());
                assertEquals(1, result.getInt(1));
            }
        }
    }
}
