package com.minesource.economy.core;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

final class OrderBookTest {
    private Connection database() throws Exception {
        Class.forName("org.sqlite.JDBC");
        Connection connection = DriverManager.getConnection("jdbc:sqlite::memory:");
        try (Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE prices(id INTEGER PRIMARY KEY AUTOINCREMENT, price TEXT NOT NULL)");
        }
        try (PreparedStatement insert = connection.prepareStatement("INSERT INTO prices(price) VALUES(?)")) {
            for (String price : List.of(
                    "999999999999999999999999.00000002",
                    "10.00000000",
                    "999999999999999999999998.99999999",
                    "9.99999999",
                    "999999999999999999999999.00000001",
                    "10.00000000")) {
                insert.setString(1, price);
                insert.executeUpdate();
            }
        }
        return connection;
    }

    private List<String> prices(Connection connection, boolean ascending) throws Exception {
        List<String> result = new ArrayList<>();
        String sql = "SELECT price FROM prices ORDER BY " + OrderBook.exactPriceOrder("price", ascending) + ", id ASC";
        try (Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery(sql)) {
            while (rs.next()) result.add(rs.getString(1));
        }
        return result;
    }

    @Test
    void ascendingPriceTimePriorityIsExactBeyondDoublePrecision() throws Exception {
        try (Connection connection = database()) {
            assertEquals(List.of(
                    "9.99999999",
                    "10.00000000",
                    "10.00000000",
                    "999999999999999999999998.99999999",
                    "999999999999999999999999.00000001",
                    "999999999999999999999999.00000002"), prices(connection, true));
        }
    }

    @Test
    void descendingPriceTimePriorityIsExactBeyondDoublePrecision() throws Exception {
        try (Connection connection = database()) {
            assertEquals(List.of(
                    "999999999999999999999999.00000002",
                    "999999999999999999999999.00000001",
                    "999999999999999999999998.99999999",
                    "10.00000000",
                    "10.00000000",
                    "9.99999999"), prices(connection, false));
        }
    }
}
