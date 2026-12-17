package dev.minesource.qa;

import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Holds bounded SQLite write locks for persistence-failure tests on disposable plugin data.
 * Paths are restricted to existing database files beneath the ephemeral server's plugins folder.
 */
public final class SqliteLockManager implements AutoCloseable {
    private final Path serverRoot;
    private final Map<String, Connection> activeLocks = new LinkedHashMap<>();
    private static final int MAX_LOCKS = 8;

    public SqliteLockManager(Path serverRoot) throws Exception {
        this.serverRoot = serverRoot.toRealPath();
        Class.forName("org.sqlite.JDBC");
    }

    public synchronized String acquire(String lockId, String relativePath) throws Exception {
        if (lockId == null || !lockId.matches("[A-Za-z0-9_-]{1,48}"))
            throw new IllegalArgumentException("Invalid SQLite lock ID.");
        if (activeLocks.containsKey(lockId))
            throw new IllegalStateException("SQLite lock ID is already active.");
        if (activeLocks.size() >= MAX_LOCKS)
            throw new IllegalStateException("SQLite QA lock limit reached.");
        if (relativePath == null || relativePath.isBlank())
            throw new IllegalArgumentException("SQLite database path is required.");
        Path relative;
        try {
            relative = Path.of(relativePath);
        } catch (InvalidPathException exception) {
            throw new IllegalArgumentException("Invalid SQLite database path.", exception);
        }
        if (relative.isAbsolute() || relativePath.contains("\\") ||
                relativePath.startsWith("/") || relativePath.contains(":") ||
                relativePath.contains("?") || relativePath.contains("#") || relativePath.contains("%") ||
                relativePath.chars().anyMatch(character -> character < 0x20 || character == 0x7f))
            throw new IllegalArgumentException("SQLite database path must be a safe relative filesystem path.");
        for (Path part : relative) {
            if (part.toString().equals("..") || part.toString().equals("."))
                throw new IllegalArgumentException("SQLite database path traversal is not allowed.");
        }
        if (relative.getNameCount() < 3 || !relative.getName(0).toString().equals("plugins"))
            throw new IllegalArgumentException("SQLite test paths must be inside plugins/<plugin>/.");
        String filename = relative.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
        if (!(filename.endsWith(".db") || filename.endsWith(".sqlite") || filename.endsWith(".sqlite3")))
            throw new IllegalArgumentException("SQLite test target must use .db, .sqlite or .sqlite3.");
        Path candidate = serverRoot.resolve(relative).normalize();
        if (!candidate.startsWith(serverRoot) || !Files.isRegularFile(candidate))
            throw new IllegalArgumentException("SQLite database must be an existing regular file inside the sandbox.");
        Path database = candidate.toRealPath();
        if (!database.startsWith(serverRoot))
            throw new IllegalArgumentException("SQLite database symlinks may not escape the sandbox.");

        Connection connection = null;
        try {
            connection = DriverManager.getConnection("jdbc:sqlite:" + database);
            try (Statement statement = connection.createStatement()) {
                statement.execute("PRAGMA busy_timeout=0");
                // Acquire the write reservation before checking integrity to avoid a
                // writer changing the database between quick_check and BEGIN IMMEDIATE.
                statement.execute("BEGIN IMMEDIATE");
                try (ResultSet check = statement.executeQuery("PRAGMA quick_check(1)")) {
                    if (!check.next() || !"ok".equalsIgnoreCase(check.getString(1)))
                        throw new IllegalStateException("SQLite QA target failed integrity quick_check.");
                }
            }
            activeLocks.put(lockId, connection);
            return database.toString();
        } catch (Exception exception) {
            if (connection != null) {
                try { connection.close(); } catch (Exception closeFailure) {
                    exception.addSuppressed(closeFailure);
                }
            }
            throw exception;
        }
    }

    public synchronized boolean release(String lockId) throws Exception {
        Connection connection = activeLocks.get(lockId);
        if (connection == null) return false;
        connection.close();
        activeLocks.remove(lockId);
        return true;
    }

    public synchronized int activeCount() {
        return activeLocks.size();
    }

    @Override
    public synchronized void close() throws Exception {
        Exception failure = null;
        var iterator = activeLocks.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<String, Connection> entry = iterator.next();
            try {
                entry.getValue().close();
                iterator.remove();
            } catch (Exception exception) {
                if (failure == null) failure = exception;
                else failure.addSuppressed(exception);
            }
        }
        if (failure != null) throw failure;
    }
}
