package com.economycore.core;

import static org.junit.jupiter.api.Assertions.*;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import org.junit.jupiter.api.Test;

final class MigrationsTest {
    @Test
    void freshDatabaseReceivesDurableMailboxSchema() throws Exception {
        Class.forName("org.sqlite.JDBC");
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite::memory:")) {
            Migrations.run(null, connection);

            try (Statement statement = connection.createStatement();
                 ResultSet result = statement.executeQuery("SELECT value FROM meta WHERE key='schema_version'")) {
                assertTrue(result.next());
                assertEquals("6", result.getString(1));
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
