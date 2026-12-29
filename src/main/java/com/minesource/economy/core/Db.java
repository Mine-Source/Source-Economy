package com.minesource.economy.core;

import java.io.File;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Date;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CancellationException;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.Semaphore;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.Collection;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.logging.Level;

/** Storage access with one serialized economic writer, bounded read workers, and isolated backup work. */
public final class Db {
    private final SourceEconomyPlugin plugin;
    private final ThreadPoolExecutor exec;
    private final ThreadPoolExecutor readExec;
    private final ThreadPoolExecutor backupExec;
    private final int writeQueueCapacity;
    private final int readQueueCapacity;
    private final int backupKeep;
    private final AtomicLong taskSequence = new AtomicLong();
    private final AtomicLong lastHealthWarningAt = new AtomicLong();
    private final AtomicLong lastReportedRejectedWrites = new AtomicLong();
    private final AtomicLong lastReportedRejectedReads = new AtomicLong();
    private final Set<Connection> readConnections = ConcurrentHashMap.newKeySet();
    private final ThreadLocal<Connection> threadReadConnection = new ThreadLocal<>();
    private volatile StorageBackend backend;
    private volatile java.sql.Driver jdbcDriver;
    private volatile String jdbcUrl;
    private volatile Connection conn;
    private volatile long reconnectNotBeforeNanos;
    private volatile long reconnectBackoffMillis = 1_000L;
    private final AtomicLong lastReconnectWarningAt = new AtomicLong();
    private File file;
    private final AtomicLong rejectedWrites = new AtomicLong();
    private final AtomicLong rejectedReads = new AtomicLong();
    private final AtomicLong writeQueueWaitNanos = new AtomicLong();
    private final AtomicLong writeExecutionNanos = new AtomicLong();
    private final AtomicLong readQueueWaitNanos = new AtomicLong();
    private final AtomicLong readExecutionNanos = new AtomicLong();

    public record QueueStats(int writeQueued, int writeCapacity, int writeActive, long writeCompleted, long rejectedWrites,
                             int readQueued, int readCapacity, int readActive, long readCompleted, long rejectedReads,
                             long avgWriteQueueWaitMicros, long avgWriteExecutionMicros,
                             long avgReadQueueWaitMicros, long avgReadExecutionMicros) {}

    public enum WritePriority {
        CRITICAL(0), NORMAL(10), MAINTENANCE(20);
        private final int weight;
        WritePriority(int weight) { this.weight = weight; }
    }

    private record PrioritizedTask(int priority, long sequence, Runnable action) implements Runnable {
        @Override public void run() { action.run(); }
    }

    /** Priority ordering with a hard capacity; unlike PriorityBlockingQueue this cannot grow unbounded. */
    private static final class BoundedPriorityQueue extends PriorityBlockingQueue<Runnable> {
        private final Semaphore permits;
        BoundedPriorityQueue(int capacity) {
            super(11, Comparator.comparingInt((Runnable task) -> ((PrioritizedTask) task).priority())
                    .thenComparingLong(task -> ((PrioritizedTask) task).sequence()));
            permits = new Semaphore(capacity);
        }
        @Override public boolean offer(Runnable task) {
            if (!permits.tryAcquire()) return false;
            Runnable wrapped = task instanceof PrioritizedTask ? task
                    : new PrioritizedTask(WritePriority.NORMAL.weight, 0L, task);
            boolean accepted = false;
            try { accepted = super.offer(wrapped); return accepted; }
            finally { if (!accepted) permits.release(); }
        }
        @Override public Runnable take() throws InterruptedException {
            Runnable task = super.take();
            permits.release();
            return task;
        }
        @Override public Runnable poll() {
            Runnable task = super.poll();
            if (task != null) permits.release();
            return task;
        }
        @Override public Runnable poll(long timeout, TimeUnit unit) throws InterruptedException {
            Runnable task = super.poll(timeout, unit);
            if (task != null) permits.release();
            return task;
        }
        @Override public int remainingCapacity() { return permits.availablePermits(); }
        @Override public boolean remove(Object target) {
            for (Runnable task : super.toArray(new Runnable[0])) {
                if (task == target || task instanceof PrioritizedTask prioritized && prioritized.action() == target) {
                    if (super.remove(task)) { permits.release(); return true; }
                }
            }
            return false;
        }
        @Override public int drainTo(Collection<? super Runnable> target) { return drainTo(target, Integer.MAX_VALUE); }
        @Override public int drainTo(Collection<? super Runnable> target, int maxElements) {
            int drained = super.drainTo(target, maxElements);
            if (drained > 0) permits.release(drained);
            return drained;
        }
    }

    public Db(SourceEconomyPlugin plugin) {
        this.plugin = plugin;
        int writeCapacity = Math.max(128, Math.min(8192, plugin.getConfig().getInt("database.write-queue-capacity", 2048)));
        int readCapacity = Math.max(32, Math.min(2048, plugin.getConfig().getInt("database.read-queue-capacity", 256)));
        int readThreads = Math.max(1, Math.min(4, plugin.getConfig().getInt("database.read-threads", 2)));
        this.writeQueueCapacity = writeCapacity;
        this.readQueueCapacity = readCapacity;
        this.backupKeep = Math.max(1, Math.min(100, plugin.getConfig().getInt("database.backup.keep", 20)));
        this.exec = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new BoundedPriorityQueue(writeCapacity), r -> {
                    Thread t = new Thread(r, "SourceEconomy-DB-Writer");
                    t.setDaemon(true);
                    return t;
                }, new ThreadPoolExecutor.AbortPolicy());
        this.readExec = new ThreadPoolExecutor(readThreads, readThreads, 0L, TimeUnit.MILLISECONDS,
                new java.util.concurrent.ArrayBlockingQueue<>(readCapacity), r -> {
                    Thread t = new Thread(r, "SourceEconomy-DB-Reader");
                    t.setDaemon(true);
                    return t;
                }, new ThreadPoolExecutor.AbortPolicy());
        this.backupExec = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new java.util.concurrent.ArrayBlockingQueue<>(4), r -> {
                    Thread t = new Thread(r, "SourceEconomy-DB-Backup");
                    t.setDaemon(true);
                    return t;
                }, new ThreadPoolExecutor.AbortPolicy());
    }

    public boolean supportsFileBackup() {
        StorageBackend current = backend;
        return current != null && current.supportsFileBackup();
    }

    public File backupDir() {
        if (!supportsFileBackup()) {
            throw new IllegalStateException("The selected storage backend does not support local file snapshots.");
        }
        File d = new File(plugin.getDataFolder(), "backups");
        if (!d.isDirectory() && !d.mkdirs() && !d.isDirectory()) {
            throw new IllegalStateException("No se pudo crear el directorio de copias: " + d);
        }
        return d;
    }

    SqlDialect dialect() {
        StorageBackend current = backend;
        if (current == null) throw new IllegalStateException("Storage backend is not initialized");
        return current.dialect();
    }

    public void open() throws Exception {
        String configuredProvider = plugin.getConfig().getString("database.provider", "sqlite");
        String provider = configuredProvider == null ? "sqlite"
                : configuredProvider.trim().toLowerCase(java.util.Locale.ROOT);
        if (!java.util.Set.of("sqlite", "mysql", "mariadb").contains(provider)) {
            throw new IllegalStateException("Unsupported database.provider '" + provider
                    + "'. Supported providers are sqlite, mysql and mariadb.");
        }
        if ("sqlite".equals(provider)) {
            File dir = new File(plugin.getDataFolder(), "data");
            if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) {
                throw new SQLException("Could not create database directory: " + dir);
            }
            file = new File(dir, "economy.db");
        } else {
            file = null;
        }
        backend = StorageBackends.create(plugin);
        jdbcDriver = backend.driver();
        plugin.getLogger().info("Storage backend: " + backend.id() + " ("
                + jdbcDriver.getMajorVersion() + "." + jdbcDriver.getMinorVersion() + ")");
        jdbcUrl = backend.jdbcUrl(file);
        Connection opened = backend.connect(jdbcUrl);
        conn = opened;
        try {
            String synchronous = plugin.getConfig().getString("database.synchronous", "FULL");
            if (synchronous == null || !java.util.Set.of("FULL", "NORMAL").contains(synchronous.toUpperCase(java.util.Locale.ROOT))) {
                plugin.getLogger().warning("database.synchronous inválido; se usará FULL para priorizar la durabilidad.");
                synchronous = "FULL";
            }
            backend.initialize(opened, synchronous);
            backend.configure(opened, false);
            backend.verifyMigrationCapabilities(opened);
            Migrations.run(this, opened, backend.dialect());
            backend.verifySchema(opened);
        } catch (Exception | Error startupFailure) {
            try {
                opened.close();
            } catch (SQLException closeFailure) {
                startupFailure.addSuppressed(closeFailure);
            } finally {
                if (conn == opened) conn = null;
            }
            throw startupFailure;
        }
    }

    /** Whether startup completed and the storage connection is still usable. */
    public boolean isOpen() {
        Connection current = conn;
        try { return current != null && !current.isClosed(); }
        catch (SQLException ignored) { return false; }
    }

    /**
     * Reopens the serialized writer after a connection has been discarded.
     * The failed economic operation is never replayed: only later queue entries
     * may use the newly verified connection.
     */
    private Connection ensureWriterConnection() throws SQLException {
        StorageBackend selected = backend;
        String url = jdbcUrl;
        if (selected == null || url == null) {
            throw new SQLException("Storage backend is not initialized");
        }

        Connection current = conn;
        if (current != null) {
            try {
                if (!current.isClosed()) return current;
            } catch (SQLException ignored) {
                // Treat an unreadable connection state as a broken physical session.
            }
            if (conn == current) conn = null;
            try { current.close(); } catch (SQLException ignored) {}
        }

        long now = System.nanoTime();
        if (now < reconnectNotBeforeNanos) {
            throw new SQLException("Database writer reconnection is in backoff; the current operation was not executed.");
        }

        Connection opened = null;
        try {
            opened = selected.connect(url);
            String synchronous = plugin.getConfig().getString("database.synchronous", "FULL");
            if (synchronous == null || !Set.of("FULL", "NORMAL").contains(synchronous.toUpperCase(java.util.Locale.ROOT))) {
                synchronous = "FULL";
            }
            selected.initialize(opened, synchronous);
            selected.configure(opened, false);
            selected.verifyMigrationCapabilities(opened);
            selected.verifySchema(opened);

            conn = opened;
            reconnectBackoffMillis = 1_000L;
            reconnectNotBeforeNanos = 0L;
            plugin.getLogger().info("Database writer connection restored; subsequent operations may continue.");
            return opened;
        } catch (SQLException | RuntimeException | Error failure) {
            if (opened != null) {
                try { opened.close(); } catch (SQLException closeFailure) { failure.addSuppressed(closeFailure); }
            }
            long delay = scheduleReconnectBackoff();
            logWriterReconnectFailure(failure, delay);
            if (failure instanceof Error error) throw error;
            if (failure instanceof SQLException sqlFailure) throw sqlFailure;
            throw new SQLException("Could not restore the database writer connection.", failure);
        }
    }

    private long scheduleReconnectBackoff() {
        long delay = reconnectBackoffMillis;
        reconnectNotBeforeNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(delay);
        reconnectBackoffMillis = Math.min(30_000L, delay * 2L);
        return delay;
    }

    private void logWriterReconnectFailure(Throwable failure, long delayMillis) {
        long now = System.currentTimeMillis();
        long previous = lastReconnectWarningAt.get();
        if (now - previous < 30_000L || !lastReconnectWarningAt.compareAndSet(previous, now)) return;
        plugin.getLogger().log(Level.WARNING,
                "Database writer is unavailable; next reconnection attempt in " + delayMillis
                        + " ms. The interrupted economic operation was not replayed.", failure);
    }

    /** Blocking access to the raw connection; only valid during startup before async use begins. */
    public Connection raw() { return conn; }

    /**
     * A transaction that can be abandoned while queued or executing SQL, but not after
     * it crosses the commit boundary. Synchronous Bukkit adapters can fail fast without
     * leaving a queued debit that executes after its caller has cancelled.
     */
    public static final class CancellableTransaction<T> {
        private static final int QUEUED = 0;
        private static final int RUNNING = 1;
        private static final int CANCELLED = 2;
        private static final int COMMITTING = 3;
        private static final int DONE = 4;

        private final CompletableFuture<T> future = new CompletableFuture<>();
        private final AtomicInteger state = new AtomicInteger(QUEUED);

        public CompletableFuture<T> future() { return future; }

        /** Returns true only when commit has not started and is now prevented. */
        public boolean cancelBeforeCommit() {
            for (;;) {
                int current = state.get();
                if (current != QUEUED && current != RUNNING) return false;
                if (state.compareAndSet(current, CANCELLED)) return true;
            }
        }
    }

    /** Serialized economic write transaction. */
    public <T> CompletableFuture<T> tx(SqlFn<T> fn) { return tx(fn, WritePriority.NORMAL); }

    /** Use for balance-changing operations that must outrank background maintenance. */
    public <T> CompletableFuture<T> txCritical(SqlFn<T> fn) { return tx(fn, WritePriority.CRITICAL); }

    /** Use only for reconstructible reports/snapshots and other non-economic maintenance. */
    public <T> CompletableFuture<T> txMaintenance(SqlFn<T> fn) { return tx(fn, WritePriority.MAINTENANCE); }

    private <T> CompletableFuture<T> tx(SqlFn<T> fn, WritePriority priority) {
        return tx(fn, priority, true);
    }

    /** Reserved for cluster heartbeat/identity shutdown control that must recover a stale node row. */
    <T> CompletableFuture<T> txClusterControl(SqlFn<T> fn) {
        return tx(fn, WritePriority.CRITICAL, false);
    }

    private <T> CompletableFuture<T> tx(SqlFn<T> fn, WritePriority priority, boolean enforceClusterIdentity) {
        CompletableFuture<T> f = new CompletableFuture<>();
        long queuedAt = System.nanoTime();
        Runnable action = () -> runTx(fn, f, null, queuedAt, enforceClusterIdentity);
        try {
            exec.execute(new PrioritizedTask(priority.weight, taskSequence.incrementAndGet(), action));
        } catch (RejectedExecutionException e) {
            rejectedWrites.incrementAndGet();
            f.completeExceptionally(e);
        }
        return f;
    }

    /**
     * Bounded read-only transaction on an independent WAL connection. SQLite query_only
     * makes accidental writes fail rather than silently bypassing the serialized writer.
     */
    public <T> CompletableFuture<T> read(SqlFn<T> fn) {
        CompletableFuture<T> f = new CompletableFuture<>();
        long queuedAt = System.nanoTime();
        try {
            readExec.execute(() -> runRead(fn, f, queuedAt));
        } catch (RejectedExecutionException e) {
            rejectedReads.incrementAndGet();
            f.completeExceptionally(e);
        }
        return f;
    }

    private Connection readConnection() throws SQLException {
        Connection current = threadReadConnection.get();
        if (current != null) {
            try {
                if (!current.isClosed()) return current;
            } catch (SQLException ignored) {
                // A stale socket can make even isClosed() unreliable; evict it below.
            }
            threadReadConnection.remove();
            readConnections.remove(current);
            try { current.close(); } catch (SQLException ignored) {}
        }
        java.sql.Driver driver = jdbcDriver;
        String url = jdbcUrl;
        if (driver == null || url == null) throw new SQLException("Database read pool is not initialized");
        StorageBackend currentBackend = backend;
        if (currentBackend == null) throw new SQLException("Storage backend is not initialized");
        Connection opened = currentBackend.connect(url);
        try {
            currentBackend.configure(opened, true);
        } catch (SQLException | RuntimeException | Error failure) {
            try { opened.close(); } catch (SQLException closeFailure) { failure.addSuppressed(closeFailure); }
            throw failure;
        }
        threadReadConnection.set(opened);
        readConnections.add(opened);
        return opened;
    }

    private <T> void runRead(SqlFn<T> fn, CompletableFuture<T> future, long queuedAt) {
        long startedAt = System.nanoTime();
        updateAverage(readQueueWaitNanos, startedAt - queuedAt);
        try {
            for (int attempt = 0; attempt < 2; attempt++) {
            Connection connection = null;
            try {
                connection = readConnection();
                connection.setAutoCommit(false);
                T result = fn.apply(new Tx(connection, backend.dialect()));
                connection.commit();
                connection.setAutoCommit(true);
                future.complete(result);
                return;
            } catch (Throwable failure) {
                if (connection != null) {
                    try { connection.rollback(); } catch (SQLException rollback) { failure.addSuppressed(rollback); }
                    // A failed read transaction is safe to retry once only when its
                    // physical transport failed. Always evict the possibly stale session.
                    try { connection.close(); } catch (SQLException close) { failure.addSuppressed(close); }
                    readConnections.remove(connection);
                    if (threadReadConnection.get() == connection) threadReadConnection.remove();
                }
                if (attempt == 0 && isConnectionFailure(failure)) {
                    continue;
                }
                future.completeExceptionally(failure);
                if (!(failure instanceof EcoException)) {
                    plugin.getLogger().log(Level.WARNING, "Read-only database query failed", failure);
                }
                rethrowError(failure);
                return;
            }
        }
        } finally {
            updateAverage(readExecutionNanos, System.nanoTime() - startedAt);
        }
    }

    private static void updateAverage(AtomicLong average, long sample) {
        average.updateAndGet(old -> old == 0 ? sample : (old * 7L + sample) / 8L);
    }

    public QueueStats queueStats() {
        return new QueueStats(exec.getQueue().size(), writeQueueCapacity, exec.getActiveCount(), exec.getCompletedTaskCount(), rejectedWrites.get(),
                readExec.getQueue().size(), readQueueCapacity, readExec.getActiveCount(), readExec.getCompletedTaskCount(), rejectedReads.get(),
                writeQueueWaitNanos.get() / 1_000L, writeExecutionNanos.get() / 1_000L,
                readQueueWaitNanos.get() / 1_000L, readExecutionNanos.get() / 1_000L);
    }

    /** Emits a rate-limited warning only when a queue is saturated or work is persistently slow. */
    public void logQueueHealth() {
        QueueStats stats = queueStats();
        boolean rejected = stats.rejectedWrites() > lastReportedRejectedWrites.get()
                || stats.rejectedReads() > lastReportedRejectedReads.get();
        boolean saturated = stats.writeQueued() * 4 >= stats.writeCapacity() * 3
                || stats.readQueued() * 4 >= stats.readCapacity() * 3;
        boolean slow = stats.avgWriteExecutionMicros() >= 250_000L
                || stats.avgReadExecutionMicros() >= 250_000L;
        if (!rejected && !saturated && !slow) return;
        long now = System.currentTimeMillis();
        long previous = lastHealthWarningAt.get();
        if (now - previous < 60_000L || !lastHealthWarningAt.compareAndSet(previous, now)) return;
        lastReportedRejectedWrites.set(stats.rejectedWrites());
        lastReportedRejectedReads.set(stats.rejectedReads());
        plugin.getLogger().warning("Database pressure: writeQueue=" + stats.writeQueued() + "/" + stats.writeCapacity()
                + ", readQueue=" + stats.readQueued() + "/" + stats.readCapacity()
                + ", activeReaders=" + stats.readActive()
                + ", avgWriteWait=" + stats.avgWriteQueueWaitMicros() + "us"
                + ", avgWriteTime=" + stats.avgWriteExecutionMicros() + "us"
                + ", avgReadWait=" + stats.avgReadQueueWaitMicros() + "us"
                + ", avgReadTime=" + stats.avgReadExecutionMicros() + "us"
                + ", rejectedWrites=" + stats.rejectedWrites() + ", rejectedReads=" + stats.rejectedReads());
    }

    public <T> CancellableTransaction<T> txCancellable(SqlFn<T> fn) {
        CancellableTransaction<T> operation = new CancellableTransaction<>();
        try {
            long queuedAt = System.nanoTime();
            Runnable action = () -> runTx(fn, operation.future, operation.state, queuedAt, true);
            exec.execute(new PrioritizedTask(WritePriority.CRITICAL.weight, taskSequence.incrementAndGet(), action));
        } catch (RejectedExecutionException e) {
            rejectedWrites.incrementAndGet();
            operation.state.set(CancellableTransaction.DONE);
            operation.future.completeExceptionally(e);
        }
        return operation;
    }

    private void enforceClusterWriteIdentity(Tx tx) throws SQLException {
        if (!plugin.clusterEnabled()) return;
        String instanceId = plugin.clusterInstanceId();
        if (instanceId == null) {
            throw new SQLException("Shared database writes are blocked until this process claims its cluster node identity.");
        }
        if (!plugin.clusterOperationsReady() && !plugin.clusterStartupWritesAllowed()) {
            throw new SQLException("Shared database writes are paused until this node completes cluster cache recovery.");
        }
        if (!ClusterNodeStore.lockCurrentInstance(tx, plugin.clusterServerId(), instanceId,
                plugin.clusterOnlineWindowMillis())) {
            throw new SQLException("This Source Economy process no longer owns a fresh ONLINE cluster identity; write rejected.");
        }
    }

    private <T> void runTx(SqlFn<T> fn, CompletableFuture<T> f, AtomicInteger control, long queuedAt,
                           boolean enforceClusterIdentity) {
        long startedAt = System.nanoTime();
        updateAverage(writeQueueWaitNanos, startedAt - queuedAt);
        try {
        if (control != null && !control.compareAndSet(
                CancellableTransaction.QUEUED, CancellableTransaction.RUNNING)) {
            control.set(CancellableTransaction.DONE);
            f.completeExceptionally(new CancellationException("Transaction cancelled before execution"));
            return;
        }

        Connection c;
        try {
            c = ensureWriterConnection();
        } catch (Throwable connectionFailure) {
            if (control != null) control.set(CancellableTransaction.DONE);
            f.completeExceptionally(connectionFailure);
            rethrowError(connectionFailure);
            return;
        }

        Tx tx = new Tx(c, backend.dialect());
        T r;
        boolean commitAttempted = false;
        try {
            c.setAutoCommit(false);
            if (enforceClusterIdentity) enforceClusterWriteIdentity(tx);
            r = fn.apply(tx);
            if (control != null && !control.compareAndSet(
                    CancellableTransaction.RUNNING, CancellableTransaction.COMMITTING)) {
                throw new CancellationException("Transaction cancelled before commit");
            }
            commitAttempted = true;
            c.commit();
            if (control != null) control.set(CancellableTransaction.DONE);
        } catch (Throwable t) {
            boolean rollbackSucceeded = false;
            if (!commitAttempted) {
                try {
                    c.rollback();
                    rollbackSucceeded = true;
                } catch (Throwable rollbackFailure) {
                    t.addSuppressed(rollbackFailure);
                    plugin.getLogger().log(Level.SEVERE, "Rollback failed; database connection is being discarded", rollbackFailure);
                }
            } else {
                plugin.getLogger().log(Level.SEVERE,
                        "Commit outcome is uncertain; discarding writer connection to prevent unsafe reuse", t);
            }
            if (!(t instanceof EcoException) && !(t instanceof CancellationException)) {
                plugin.getLogger().log(Level.SEVERE, "Database error", t);
            }
            if (rollbackSucceeded) {
                try {
                    c.setAutoCommit(true);
                } catch (SQLException resetFailure) {
                    t.addSuppressed(resetFailure);
                    rollbackSucceeded = false;
                }
            }
            boolean connectionFailure = isConnectionFailure(t);
            if (commitAttempted || !rollbackSucceeded || connectionFailure) {
                // A failed COMMIT has an ambiguous outcome. A failed rollback or a
                // transport failure makes the physical session unsafe to reuse.
                if (conn == c) conn = null;
                if (!rollbackSucceeded || connectionFailure) scheduleReconnectBackoff();
                try { c.close(); } catch (SQLException closeFailure) { t.addSuppressed(closeFailure); }
            }
            if (control != null) control.set(CancellableTransaction.DONE);
            f.completeExceptionally(t);
            rethrowError(t);
            return;
        }

        try {
            c.setAutoCommit(true);
        } catch (SQLException resetFailure) {
            plugin.getLogger().log(Level.SEVERE, "Could not restore writer connection after commit; discarding it", resetFailure);
            if (conn == c) conn = null;
            try { c.close(); } catch (SQLException closeFailure) {
                resetFailure.addSuppressed(closeFailure);
            }
        }
        // The commit already happened: a failure in post-commit hooks must never be reported as a failed transaction.
        try {
            tx.finish();
        } catch (Throwable t) {
            plugin.getLogger().log(Level.SEVERE, "Post-commit hook failed", t);
            f.complete(r);
            rethrowError(t);
            return;
        }
        f.complete(r);
        } finally {
            updateAverage(writeExecutionNanos, System.nanoTime() - startedAt);
        }
    }

    private static boolean isConnectionFailure(Throwable failure) {
        for (Throwable current = failure; current != null; current = current.getCause()) {
            if (current instanceof java.sql.SQLRecoverableException
                    || current instanceof java.sql.SQLNonTransientConnectionException
                    || current instanceof java.sql.SQLTransientConnectionException) return true;
            if (current instanceof SQLException sql) {
                for (SQLException item = sql; item != null; item = item.getNextException()) {
                    String state = item.getSQLState();
                    if (state != null && state.startsWith("08")) return true;
                    int code = item.getErrorCode();
                    if (code == 1047 || code == 1053 || code == 2006 || code == 2013 || code == 2055) return true;
                }
            }
        }
        return false;
    }

    private static void rethrowError(Throwable t) {
        if (t instanceof Error error) throw error;
    }

    /** Runs a transaction and delivers the result (or error) on the main thread. */
    public <T> void run(SqlFn<T> fn, Consumer<T> ok, Consumer<Throwable> err) {
        tx(fn).whenComplete((r, t) -> Tasks.sync(() -> {
            if (t != null) err.accept(unwrap(t));
            else ok.accept(r);
        }));
    }

    public static Throwable unwrap(Throwable t) {
        while ((t instanceof java.util.concurrent.CompletionException || t instanceof java.util.concurrent.ExecutionException) && t.getCause() != null) t = t.getCause();
        return t;
    }

    /** Creates a consistent snapshot using VACUUM INTO (safe with WAL). */
    public CompletableFuture<File> backup(String label) {
        return backup(label, true);
    }

    /** Creates a safety snapshot without rotating older files that may be the selected restore source. */
    public CompletableFuture<File> backupPreservingHistory(String label) {
        return backup(label, false);
    }

    private CompletableFuture<File> backup(String label, boolean rotateBackups) {
        if (label == null || !label.matches("[a-zA-Z0-9_-]{1,40}")) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Etiqueta de copia inválida"));
        }
        StorageBackend selectedBackend = backend;
        if (selectedBackend == null || !selectedBackend.supportsFileBackup()) {
            return CompletableFuture.failedFuture(new SQLException(
                    "The selected storage backend does not support local file snapshots."));
        }
        CompletableFuture<File> f = new CompletableFuture<>();
        try {
            backupExec.execute(() -> {
                File out = null;
                try {
                    out = newBackupFile(label);
                    java.sql.Driver driver = jdbcDriver;
                    String url = jdbcUrl;
                    if (driver == null || url == null) throw new SQLException("Database is not initialized; backup skipped.");
                    StorageBackend currentBackend = backend;
                    if (currentBackend == null || !currentBackend.supportsFileBackup()) {
                        throw new SQLException("The selected storage backend does not support local file snapshots.");
                    }
                    try (Connection current = currentBackend.connect(url)) {
                        currentBackend.backup(current, out);
                    }
                    if (!out.isFile() || out.length() == 0) throw new SQLException("La copia de seguridad está vacía");
                    currentBackend.verifyFileBackup(out, Migrations.currentVersion());
                    if (rotateBackups) rotate();
                    f.complete(out);
                } catch (Throwable t) {
                    if (out != null) {
                        try { Files.deleteIfExists(out.toPath()); } catch (Exception cleanup) { t.addSuppressed(cleanup); }
                    }
                    plugin.getLogger().log(Level.WARNING, "Backup failed", t);
                    f.completeExceptionally(t);
                    rethrowError(t);
                }
            });
        } catch (RejectedExecutionException e) {
            f.completeExceptionally(e);
        }
        return f;
    }

    /** Used by migrations during open(), already on the calling thread. */
    void backupNow(String label) throws SQLException {
        if (label == null || !label.matches("[a-zA-Z0-9_-]{1,40}")) {
            throw new SQLException("Etiqueta de copia previa a migración inválida");
        }
        if (backend == null || !backend.supportsFileBackup()) {
            throw new SQLException("The selected storage backend does not support local file snapshots.");
        }
        File out = null;
        try {
            out = newBackupFile(label);
            backend.backup(conn, out);
            if (!out.isFile() || out.length() == 0) throw new SQLException("La copia previa a migración está vacía");
            backend.verifyFileBackup(out, Migrations.currentVersion());
            rotate();
        } catch (Throwable t) {
            if (out != null) {
                try { Files.deleteIfExists(out.toPath()); } catch (Exception cleanup) { t.addSuppressed(cleanup); }
            }
            plugin.getLogger().log(Level.SEVERE, "Pre-migration backup failed; migration aborted to protect existing data.", t);
            rethrowError(t);
            throw t instanceof SQLException se ? se : new SQLException("No se pudo crear la copia previa a la migración; se cancela la migración.", t);
        }
    }

    private File newBackupFile(String label) {
        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss-SSS").format(new Date());
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        return new File(backupDir(), label + "-" + stamp + "-" + suffix + ".db");
    }

    /**
     * Installs a verified backup after the database connection has been closed by plugin shutdown.
     * The backup must be a regular .db file directly inside this plugin's backups directory.
     */
    public void installBackup(File backup) throws Exception {
        if (conn != null) throw new IllegalStateException("Database connection is still open; refusing to replace the live database.");
        if (file == null) throw new IllegalStateException("Database path is not initialized.");
        File backups = backupDir().getCanonicalFile();
        File source = backup == null ? null : backup.getCanonicalFile();
        if (source == null || !source.isFile() || !source.getName().endsWith(".db")
                || !backups.equals(source.getParentFile())) {
            throw new IllegalArgumentException("Backup must be a .db file directly inside " + backups);
        }
        if (source.equals(file.getCanonicalFile())) throw new IllegalArgumentException("Cannot restore the live database file.");
        File temporary = new File(file.getParentFile(), "economy.restore.tmp");
        try {
            Files.copy(source.toPath(), temporary.toPath(), StandardCopyOption.REPLACE_EXISTING);
            try (FileChannel channel = FileChannel.open(temporary.toPath(), StandardOpenOption.WRITE)) {
                channel.force(true);
            }
            verifyBackup(temporary);
            Files.deleteIfExists(new File(file.getPath() + "-wal").toPath());
            Files.deleteIfExists(new File(file.getPath() + "-shm").toPath());
            try {
                Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
            try (FileChannel directory = FileChannel.open(file.getParentFile().toPath(), StandardOpenOption.READ)) {
                directory.force(true);
            } catch (Exception ignored) {
                // Directory fsync is not supported by every filesystem; the database file itself is already synced.
            }
        } finally {
            Files.deleteIfExists(temporary.toPath());
        }
    }

    private void verifyBackup(File candidate) throws Exception {
        StorageBackend current = backend;
        if (current == null || !current.supportsFileBackup()) {
            throw new SQLException("The active storage backend cannot verify file backups.");
        }
        current.verifyFileBackup(candidate, Migrations.currentVersion());
    }

    private void rotate() {
        int keep = backupKeep;
        File[] files = backupDir().listFiles((d, n) -> n.endsWith(".db"));
        if (files == null || files.length <= keep) return;
        Arrays.sort(files, Comparator.comparingLong(File::lastModified));
        for (int i = 0; i < files.length - keep; i++) {
            if (!files[i].delete() && files[i].exists()) plugin.getLogger().warning("No se pudo rotar la copia antigua: " + files[i].getName());
        }
    }

    public void shutdown() {
        backupExec.shutdown();
        try {
            if (!backupExec.awaitTermination(30, TimeUnit.SECONDS))
                plugin.getLogger().warning("Backup worker did not drain within 30 seconds; active backup will finish independently.");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            plugin.getLogger().severe("Backup-pool shutdown interrupted; leaving active backup connection untouched.");
            return;
        }
        // Stop accepting new analytics/report reads first. Let in-flight read callbacks enqueue
        // any final write work before the serialized writer begins its own drain.
        readExec.shutdown();
        try {
            if (!readExec.awaitTermination(30, TimeUnit.SECONDS)) {
                plugin.getLogger().warning("Read pool did not drain within 30 seconds; closing it is deferred to avoid interrupting active JDBC work.");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            plugin.getLogger().severe("Read-pool shutdown interrupted; database connections will remain open rather than close under active queries.");
            return;
        }
        if (readExec.isTerminated()) {
            for (Connection readConnection : readConnections) {
                try { readConnection.close(); } catch (SQLException e) {
                    plugin.getLogger().log(Level.WARNING, "Closing read connection failed", e);
                }
            }
            readConnections.clear();
        }
        ThreadPoolExecutor pool = exec;
        // Keep accepting completion-triggered refunds while the current queue drains.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        int quietChecks = 0;
        try {
            while (System.nanoTime() < deadline && quietChecks < 10) {
                if (pool.getActiveCount() == 0 && pool.getQueue().isEmpty()) quietChecks++;
                else quietChecks = 0;
                Thread.sleep(100L);
            }
        } catch (InterruptedException e) {
            exec.shutdown();
            Thread.currentThread().interrupt();
            plugin.getLogger().severe("Apagado interrumpido: SQLite seguirá drenando y la conexión no se cerrará concurrentemente.");
            return;
        }
        exec.shutdown();
        boolean stopped;
        try {
            // Never cancel queued writes: a transaction may represent items already removed from an inventory.
            stopped = exec.awaitTermination(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            plugin.getLogger().severe("Apagado interrumpido: SQLite seguirá drenando en segundo plano y la conexión no se cerrará concurrentemente.");
            return;
        }
        if (!stopped) {
            int queued = pool.getQueue().size();
            plugin.getLogger().severe("El trabajador SQLite sigue activo tras el drenaje (pendientes=" + queued
                    + "); se omite el cierre concurrente de la conexión.");
            return;
        }
        if (conn != null) {
            try {
                if (backend != null) backend.checkpoint(conn);
            } catch (SQLException e) {
                plugin.getLogger().log(Level.WARNING, "Storage checkpoint failed", e);
            }
            try { conn.close(); } catch (SQLException e) { plugin.getLogger().log(Level.WARNING, "Closing database failed", e); }
            conn = null;
        }
        StorageBackend current = backend;
        if (current != null) {
            try { current.close(); }
            catch (Exception e) { plugin.getLogger().log(Level.WARNING, "Closing storage provider resources failed", e); }
        }
    }
}
