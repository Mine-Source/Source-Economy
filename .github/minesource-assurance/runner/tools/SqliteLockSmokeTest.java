package dev.minesource.qa;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/** Standalone CI smoke test; compiled outside the plugin artifact. */
public final class SqliteLockSmokeTest {
    private static void createDatabase(Path database) throws Exception {
        Files.createDirectories(database.getParent());
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + database);
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE sample (id INTEGER PRIMARY KEY, value TEXT NOT NULL)");
        }
    }

    private static boolean rejects(RunnableWithException operation) throws Exception {
        try {
            operation.run();
            return false;
        } catch (IllegalArgumentException | IllegalStateException expected) {
            return true;
        }
    }

    private static boolean fails(RunnableWithException operation) throws Exception {
        try {
            operation.run();
            return false;
        } catch (Exception expected) {
            return true;
        }
    }

    @FunctionalInterface
    private interface RunnableWithException {
        void run() throws Exception;
    }

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("minesource-sqlite-lock-smoke-");
        Path database = root.resolve("plugins/SmokePlugin/data.db");
        Path outside = null;
        boolean symlinkEscapeTested = false;
        try {
            Class.forName("org.sqlite.JDBC");
            createDatabase(database);

            SqliteLockManager locks = new SqliteLockManager(root);
            locks.acquire("ci-lock", "plugins/SmokePlugin/data.db");
            if (locks.activeCount() != 1) throw new AssertionError("SQLite lock was not registered.");
            if (!rejects(() -> locks.acquire("ci-lock", "plugins/SmokePlugin/data.db")))
                throw new AssertionError("Duplicate lock ID was accepted.");
            if (!rejects(() -> locks.acquire("../escape", "plugins/SmokePlugin/data.db")))
                throw new AssertionError("Invalid lock ID was accepted.");

            boolean writeBlocked = false;
            try (Connection writer = DriverManager.getConnection("jdbc:sqlite:" + database);
                 Statement statement = writer.createStatement()) {
                statement.execute("PRAGMA busy_timeout=0");
                statement.executeUpdate("INSERT INTO sample(value) VALUES ('blocked')");
            } catch (SQLException expected) {
                writeBlocked = expected.getMessage() != null &&
                    expected.getMessage().toLowerCase(java.util.Locale.ROOT).contains("locked");
            }
            if (!writeBlocked) throw new AssertionError("Competing SQLite write was not blocked.");

            // Simulate an interrupted migration/commit on a separate disposable DB:
            // the connection closes while a write transaction is open.
            Path interruptedDatabase = root.resolve("plugins/InterruptedPlugin/data.db");
            createDatabase(interruptedDatabase);
            try (Connection interrupted = DriverManager.getConnection("jdbc:sqlite:" + interruptedDatabase)) {
                try (Statement statement = interrupted.createStatement()) {
                    statement.execute("PRAGMA busy_timeout=0");
                    statement.execute("BEGIN IMMEDIATE");
                    statement.executeUpdate("INSERT INTO sample(value) VALUES ('interrupted-transaction')");
                }
            }
            try (Connection verify = DriverManager.getConnection("jdbc:sqlite:" + interruptedDatabase);
                 Statement statement = verify.createStatement();
                 ResultSet rows = statement.executeQuery(
                     "SELECT COUNT(*) FROM sample WHERE value='interrupted-transaction'")) {
                if (!rows.next() || rows.getInt(1) != 0)
                    throw new AssertionError("An abandoned SQLite transaction was not rolled back.");
            }
            try (Connection verify = DriverManager.getConnection("jdbc:sqlite:" + interruptedDatabase);
                 Statement statement = verify.createStatement();
                 ResultSet check = statement.executeQuery("PRAGMA quick_check(1)")) {
                if (!check.next() || !"ok".equalsIgnoreCase(check.getString(1)))
                    throw new AssertionError("SQLite integrity check failed after an abandoned transaction.");
            }
            locks.acquire("after-interrupted-transaction", "plugins/InterruptedPlugin/data.db");
            if (!locks.release("after-interrupted-transaction"))
                throw new AssertionError("SQLite lock could not be reacquired after an interrupted transaction.");

            if (!locks.release("ci-lock")) throw new AssertionError("SQLite lock could not be released.");
            if (locks.release("missing")) throw new AssertionError("Unknown SQLite lock was reported as released.");

            try (Connection writer = DriverManager.getConnection("jdbc:sqlite:" + database);
                 Statement statement = writer.createStatement()) {
                statement.executeUpdate("INSERT INTO sample(value) VALUES ('recovered')");
            }
            if (!rejects(() -> locks.acquire("escape", "plugins/../outside.db")))
                throw new AssertionError("Path traversal was not rejected.");
            if (!rejects(() -> locks.acquire("absolute", database.toAbsolutePath().toString())))
                throw new AssertionError("Absolute database path was accepted.");
            String windowsPath = "plugins" + (char) 92 + "SmokePlugin" + (char) 92 + "data.db";
            if (!rejects(() -> locks.acquire("windows-path", windowsPath)))
                throw new AssertionError("Windows path separators were accepted.");
            if (!rejects(() -> locks.acquire("missing", "plugins/SmokePlugin/missing.db")))
                throw new AssertionError("Missing database path was accepted.");
            if (!rejects(() -> locks.acquire("query-path", "plugins/SmokePlugin/data.db?mode=ro")))
                throw new AssertionError("SQLite JDBC query syntax was accepted as a filesystem path.");

            Path corrupt = root.resolve("plugins/CorruptPlugin/corrupt.db");
            Files.createDirectories(corrupt.getParent());
            Files.writeString(corrupt, "this is not a SQLite database");
            if (!fails(() -> locks.acquire("corrupt", "plugins/CorruptPlugin/corrupt.db")))
                throw new AssertionError("Corrupt SQLite database was accepted.");
            if (locks.activeCount() != 0)
                throw new AssertionError("Failed SQLite acquisition leaked an active lock.");

            outside = Files.createTempFile(root.getParent(), "minesource-sqlite-outside-", ".db");
            Path link = root.resolve("plugins/LinkPlugin/external.db");
            Files.createDirectories(link.getParent());
            boolean symlinkCreated = false;
            try {
                Files.createSymbolicLink(link, outside);
                symlinkCreated = true;
            } catch (UnsupportedOperationException | IOException unavailable) {
                // Some Windows CI environments do not grant symlink creation privileges.
            }
            if (symlinkCreated) {
                if (!rejects(() -> locks.acquire("symlink-escape", "plugins/LinkPlugin/external.db")))
                    throw new AssertionError("SQLite symlink escaping the sandbox was accepted.");
                symlinkEscapeTested = true;
            }

            for (int i = 0; i < 8; i++) {
                Path extra = root.resolve("plugins/Capacity" + i + "/data.db");
                createDatabase(extra);
                locks.acquire("capacity-" + i, "plugins/Capacity" + i + "/data.db");
            }
            if (locks.activeCount() != 8) throw new AssertionError("Expected exactly eight active locks.");
            createDatabase(root.resolve("plugins/Overflow/data.db"));
            if (!rejects(() -> locks.acquire("overflow", "plugins/Overflow/data.db")))
                throw new AssertionError("SQLite lock capacity limit was not enforced.");

            locks.close();
            if (locks.activeCount() != 0) throw new AssertionError("Close did not clear successfully released locks.");
            try (Connection writer = DriverManager.getConnection("jdbc:sqlite:" + database);
                 Statement statement = writer.createStatement()) {
                statement.executeUpdate("INSERT INTO sample(value) VALUES ('close-recovered')");
            }

            // A fresh manager models a process restart and must be able to acquire the same DB.
            SqliteLockManager restarted = new SqliteLockManager(root);
            if (restarted.activeCount() != 0) throw new AssertionError("Restart inherited stale in-memory locks.");
            restarted.acquire("restart-lock", "plugins/SmokePlugin/data.db");
            if (restarted.activeCount() != 1) throw new AssertionError("SQLite lock was not reacquired after restart.");
            if (!restarted.release("restart-lock")) throw new AssertionError("Restarted lock could not be released.");
            restarted.close();
            System.out.println(symlinkEscapeTested
                ? "MSQA_SQLITE_SYMLINK_ESCAPE_PASS"
                : "MSQA_SQLITE_SYMLINK_ESCAPE_SKIP: OS permissions do not allow symlink creation");
            System.out.println("MSQA_SQLITE_CORRUPTION_REJECTION_PASS");
            System.out.println("MSQA_SQLITE_INTERRUPTED_TRANSACTION_ROLLBACK_PASS");
            System.out.println("MSQA_SQLITE_JDBC_PATH_REJECTION_PASS");
            System.out.println("MSQA_SQLITE_LOCK_SMOKE_PASS");
        } finally {
            try (var files = Files.walk(root)) {
                files.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                    try { Files.deleteIfExists(path); } catch (Exception ignored) { }
                });
            }
            if (outside != null) Files.deleteIfExists(outside);
        }
    }
}
