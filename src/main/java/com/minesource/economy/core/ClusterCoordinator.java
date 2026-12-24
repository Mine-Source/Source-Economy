package com.minesource.economy.core;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import org.bukkit.scheduler.BukkitTask;

/**
 * Optional SQL-backed node heartbeat and per-node outbox dispatcher.
 * It is intentionally unavailable until a shared transactional backend exists.
 */
final class ClusterCoordinator {
    private final SourceEconomyPlugin plugin;
    private final String serverId;
    private final String instanceId = java.util.UUID.randomUUID().toString();
    private volatile long startedAt = -1L;
    private final long heartbeatMillis;
    private final long leaseMillis;
    private final AtomicBoolean polling = new AtomicBoolean();
    private final AtomicBoolean heartbeatHealthy = new AtomicBoolean();
    private final AtomicBoolean readyForDispatch = new AtomicBoolean();
    private final AtomicBoolean dispatchStarted = new AtomicBoolean();
    private final AtomicBoolean recoveryInProgress = new AtomicBoolean();
    private volatile CompletableFuture<Void> readiness = new CompletableFuture<>();
    private final AtomicBoolean stopped = new AtomicBoolean();
    private final AtomicBoolean wakeupPending = new AtomicBoolean();
    private final AtomicLong heartbeatGeneration = new AtomicLong();
    private final AtomicInteger immediateDrainCount = new AtomicInteger();
    private BukkitTask heartbeatTask;
    private BukkitTask pollTask;
    private BukkitTask cleanupTask;
    private volatile RedisSignalBus redisBus;

    private ClusterCoordinator(SourceEconomyPlugin plugin) {
        this.plugin = plugin;
        this.serverId = plugin.getConfig().getString("database.cluster.server-id", "").trim();
        long heartbeatSeconds = Math.max(5L,
                Math.min(30L, plugin.getConfig().getLong("database.cluster.heartbeat-seconds", 15L)));
        this.heartbeatMillis = heartbeatSeconds * 1_000L;
        this.leaseMillis = Math.max(45_000L, Math.min(60_000L, heartbeatMillis * 3L));
    }

    static ClusterCoordinator claimIfEnabled(SourceEconomyPlugin plugin) {
        if (!plugin.getConfig().getBoolean("database.cluster.enabled", false)) return null;
        ClusterCoordinator coordinator = new ClusterCoordinator(plugin);
        try {
            // Claim the node identity before journal recovery or module startup writes.
            // Dispatch remains paused until every module has registered its listeners.
            coordinator.heartbeat().get(10, TimeUnit.SECONDS);
            long heartbeatTicks = Math.max(100L, coordinator.heartbeatMillis / 50L);
            coordinator.heartbeatTask = Tasks.timer(heartbeatTicks, heartbeatTicks, coordinator::heartbeat);
            plugin.track(coordinator.heartbeatTask);
            return coordinator;
        } catch (Exception failure) {
            coordinator.stop();
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new IllegalStateException("Could not claim the shared cluster node identity before startup.", failure);
        } catch (Error failure) {
            coordinator.stop();
            throw failure;
        }
    }

    /** Starts cache recovery and event delivery only after all module listeners exist. */
    void startAfterModules() {
        if (stopped.get() || !dispatchStarted.compareAndSet(false, true)) return;
        try {
            // The main thread cannot run the scheduled heartbeat while onEnable is blocked;
            // verify ownership again after all synchronous module startup work.
            heartbeat().get(10, TimeUnit.SECONDS);
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new IllegalStateException("Cluster node identity was lost during module startup.", failure);
        }
        if (plugin.getConfig().getBoolean("database.redis.enabled", false)) {
            try {
                redisBus = new RedisSignalBus(plugin, this::poll);
                redisBus.start();
                plugin.getLogger().info("Redis Pub/Sub wake-up enabled; SQL remains the source of truth.");
            } catch (RuntimeException invalidRedisConfig) {
                plugin.getLogger().log(Level.WARNING,
                        "Redis configuration is invalid; continuing with SQL outbox polling.", invalidRedisConfig);
            }
        }
        pollTask = Tasks.timer(20L, 20L, this::poll);
        cleanupTask = Tasks.timer(1_200L, 1_200L, this::cleanup);
        plugin.track(pollTask);
        plugin.track(cleanupTask);
        startRecovery();
        poll();
    }

    long onlineWindowMillis() { return heartbeatMillis * 3L; }
    String instanceId() { return instanceId; }
    boolean readyForOperations() { return readyForDispatch.get() && heartbeatHealthy.get() && !stopped.get(); }
    boolean startupWritesAllowed() { return !dispatchStarted.get() && heartbeatHealthy.get() && !stopped.get(); }

    void whenReady(Runnable action) {
        if (action == null || stopped.get()) return;
        if (readyForOperations()) {
            Tasks.syncOrThrow(action);
            return;
        }
        CompletableFuture<Void> waitFor = readiness;
        waitFor.whenComplete((ignored, failure) -> {
            if (stopped.get()) return;
            try {
                Tasks.syncOrThrow(() -> {
                    if (stopped.get()) return;
                    if (readyForOperations()) action.run();
                    else whenReady(action);
                });
            } catch (RuntimeException schedulingFailure) {
                plugin.getLogger().log(Level.WARNING, "Could not schedule work after cluster recovery", schedulingFailure);
            }
        });
    }

    private void markNotReady() {
        readyForDispatch.set(false);
        CompletableFuture<Void> previous = readiness;
        readiness = new CompletableFuture<>();
        previous.completeExceptionally(new IllegalStateException("Cluster readiness was reset."));
    }

    void publishWakeup(String eventId) {
        RedisSignalBus bus = redisBus;
        if (bus == null || stopped.get() || !wakeupPending.compareAndSet(false, true)) return;
        try {
            Tasks.asyncOrThrow(() -> {
                try { bus.publish(eventId); }
                catch (Exception failure) {
                    plugin.getLogger().log(Level.FINE, "Redis wake-up publish failed; SQL polling will recover the event.", failure);
                } finally {
                    wakeupPending.set(false);
                }
            });
        } catch (RuntimeException schedulingFailure) {
            wakeupPending.set(false);
            plugin.getLogger().log(Level.FINE, "Redis wake-up could not be scheduled; SQL polling remains active.",
                    schedulingFailure);
        }
    }

    private CompletableFuture<Void> heartbeat() {
        if (stopped.get()) return CompletableFuture.failedFuture(
                new IllegalStateException("Cluster coordinator is stopped."));
        CompletableFuture<Void> result = plugin.db().txClusterControl(tx -> {
            // A heartbeat may have passed the outer stopped check just before shutdown.
            // Recheck inside the serialized writer transaction so it cannot resurrect
            // this node after stop() has queued the OFFLINE transition.
            if (stopped.get()) return null;
            long now = Sql.now(tx);
            if (startedAt < 0) startedAt = now;
            ClusterNodeStore.heartbeat(tx, serverId, instanceId, startedAt, now,
                    heartbeatMillis * 3L, "ONLINE", plugin.getDescription().getVersion());
            return null;
        });
        result.whenComplete((ignored, failure) -> {
            if (stopped.get()) return;
            if (failure != null) {
                heartbeatGeneration.incrementAndGet();
                heartbeatHealthy.set(false);
                readyForDispatch.set(false);
                recoveryInProgress.set(false);
                // Never serve a cached balance snapshot while this node cannot prove
                // that it still owns the shared database identity.
                Ledger.CACHE.clear();
                markNotReady();
                Throwable cause = Db.unwrap(failure);
                plugin.getLogger().log(Level.WARNING, "Cluster heartbeat failed", cause);
                if (cause instanceof java.sql.SQLException sqlFailure
                        && sqlFailure.getMessage() != null
                        && (sqlFailure.getMessage().contains("database.cluster.server-id")
                        || sqlFailure.getMessage().contains("Cluster version mismatch")
                        || sqlFailure.getMessage().contains("Active legacy cluster node"))) {
                    // A duplicate server-id would merge outbox consumers and presence.
                    // Stop this process rather than continue with an ambiguous cluster identity.
                    try {
                        Tasks.syncOrThrow(() -> {
                            if (plugin.isEnabled()) plugin.getServer().getPluginManager().disablePlugin(plugin);
                        });
                    } catch (RuntimeException schedulingFailure) {
                        plugin.getLogger().log(Level.SEVERE,
                                "Duplicate cluster server-id detected but plugin shutdown could not be scheduled.",
                                schedulingFailure);
                    }
                }
                return;
            }
            if (heartbeatHealthy.compareAndSet(false, true)) {
                startRecovery();
            }
        });
        return result;
    }

    private void startRecovery() {
        if (!dispatchStarted.get() || stopped.get() || !heartbeatHealthy.get()
                || readyForDispatch.get() || !recoveryInProgress.compareAndSet(false, true)) return;
        long generation = heartbeatGeneration.incrementAndGet();
        recoverCaches(generation);
    }

    private void recoverCaches(long generation) {
        markNotReady();
        CompletableFuture<Void> recoveryReadiness = readiness;
        try {
            Tasks.syncOrThrow(() -> {
                if (!plugin.isEnabled() || stopped.get()) return;
                Ledger.CACHE.clear();
                List<CompletableFuture<?>> recoveries = new ArrayList<>();
                try {
                    CompletableFuture<Void> currencyReload = plugin.currencies().reload();
                    recoveries.add(currencyReload.whenComplete((ignored, failure) -> {
                        if (failure != null) plugin.getLogger().log(Level.WARNING,
                                "Currency cache recovery after cluster reconnect failed", Db.unwrap(failure));
                    }));
                } catch (RuntimeException failure) {
                    recoveries.add(CompletableFuture.failedFuture(failure));
                }
                for (Module module : plugin.modules().values()) {
                    try {
                        CompletableFuture<Void> reload = module.onClusterReconnect();
                        if (reload == null) reload = CompletableFuture.completedFuture(null);
                        recoveries.add(reload.whenComplete((ignored, failure) -> {
                            if (failure != null) plugin.getLogger().log(Level.WARNING,
                                    "Module cache recovery failed after cluster reconnect: " + module.id(),
                                    Db.unwrap(failure));
                        }));
                    } catch (RuntimeException failure) {
                        recoveries.add(CompletableFuture.failedFuture(failure));
                    }
                }
                CompletableFuture.allOf(recoveries.toArray(new CompletableFuture<?>[0]))
                        .orTimeout(60, TimeUnit.SECONDS)
                        .whenComplete((ignored, failure) -> {
                            if (stopped.get() || heartbeatGeneration.get() != generation) return;
                            if (failure != null) {
                                heartbeatHealthy.set(false);
                                readyForDispatch.set(false);
                                recoveryInProgress.set(false);
                                markNotReady();
                                plugin.getLogger().log(Level.SEVERE,
                                        "Cluster cache recovery failed; outbox dispatch remains paused until recovery succeeds.",
                                        Db.unwrap(failure));
                                return;
                            }
                            if (heartbeatHealthy.get() && plugin.isEnabled()) {
                                readyForDispatch.set(true);
                                recoveryInProgress.set(false);
                                recoveryReadiness.complete(null);
                                poll();
                            }
                        });
            });
        } catch (RuntimeException schedulingFailure) {
            heartbeatHealthy.set(false);
            readyForDispatch.set(false);
            recoveryInProgress.set(false);
            markNotReady();
            plugin.getLogger().log(Level.SEVERE,
                    "Could not schedule cluster cache recovery; dispatch remains paused until the next heartbeat.",
                    schedulingFailure);
        }
    }
    private void cleanup() {
        if (!plugin.isEnabled() || !readyForOperations()) return;
        long retentionDays = Math.max(1L,
                Math.min(90L, plugin.getConfig().getLong("database.cluster.outbox-retention-days", 7L)));
        long retentionMillis = retentionDays * 86_400_000L;
        plugin.db().txMaintenance(tx -> {
            ClusterJobGuard guard = ClusterJobGuard.acquire(tx, plugin, "outbox-retention");
            if (guard == null) return 0;
            try (guard) {
                long now = Sql.now(tx);
                ClusterNodeStore.purgeStalePresence(tx, now, onlineWindowMillis());
                return OutboxStore.purgeDelivered(tx, now, retentionMillis, 100);
            }
        }).whenComplete((removed, failure) -> {
            if (failure != null) plugin.getLogger().log(Level.WARNING,
                    "Cluster outbox retention cleanup failed", Db.unwrap(failure));
            else if (removed != null && removed > 0) {
                plugin.getLogger().fine("Purged " + removed + " delivered cluster outbox events.");
            }
        });
    }

    private void continueDrain() {
        if (!plugin.isEnabled() || immediateDrainCount.incrementAndGet() >= 8) {
            immediateDrainCount.set(0);
            return;
        }
        poll();
    }

    private void poll() {
        if (!readyForOperations()) return;
        if (!polling.compareAndSet(false, true)) return;
        plugin.db().txCritical(tx ->
                OutboxStore.claimForConsumer(tx, serverId, instanceId, Sql.now(tx), leaseMillis, 8))
                .whenComplete((delivery, failure) -> {
                    if (failure != null) {
                        polling.set(false);
                        immediateDrainCount.set(0);
                        plugin.getLogger().log(Level.WARNING, "Cluster outbox claim failed", Db.unwrap(failure));
                        return;
                    }
                    if (delivery == null) {
                        polling.set(false);
                        immediateDrainCount.set(0);
                        return;
                    }
                    if (!readyForOperations()) {
                        // Leave the lease to expire; recovery must complete before dispatch.
                        polling.set(false);
                        return;
                    }
                    try {
                        Tasks.syncOrThrow(() -> dispatch(delivery));
                    } catch (RuntimeException schedulingFailure) {
                        retry(delivery, schedulingFailure);
                    }
                });
    }

    private void dispatch(OutboxStore.Delivery delivery) {
        if (!readyForOperations()) {
            polling.set(false);
            return;
        }
        if ("BALANCE_INVALIDATE".equals(delivery.event().eventType())) {
            Ledger.CACHE.remove(delivery.event().payload());
        } else if ("BALANCE_CURRENCY_INVALIDATE".equals(delivery.event().eventType())) {
            String suffix = ":" + delivery.event().payload();
            Ledger.CACHE.keySet().removeIf(key -> key.endsWith(suffix));
        }

        CompletableFuture<Void> prepared;
        try {
            prepared = prepareEvent(delivery.event());
        } catch (RuntimeException preparationFailure) {
            retry(delivery, preparationFailure);
            return;
        }
        prepared.orTimeout(30, TimeUnit.SECONDS).whenComplete((ignored, preparationFailure) -> {
            if (preparationFailure != null) {
                retry(delivery, Db.unwrap(preparationFailure));
                return;
            }
            dispatchPrepared(delivery);
        });
    }

    private void dispatchPrepared(OutboxStore.Delivery delivery) {
        if (!readyForOperations()) {
            polling.set(false);
            return;
        }
        plugin.db().txCritical(tx -> {
            long now = Sql.now(tx);
            return OutboxStore.renewForConsumer(tx, delivery.event().eventId(),
                    delivery.consumerId(), instanceId, now, leaseMillis);
        }).whenComplete((renewed, renewalFailure) -> {
            if (renewalFailure != null) {
                retry(delivery, Db.unwrap(renewalFailure));
                return;
            }
            if (!Boolean.TRUE.equals(renewed)) {
                polling.set(false);
                plugin.getLogger().warning("Cluster outbox lease was lost before dispatch: "
                        + delivery.event().eventId());
                continueDrain();
                return;
            }
            try {
                Tasks.syncOrThrow(() -> {
                    if (!readyForOperations()) {
                        polling.set(false);
                        return;
                    }
                    try {
                        plugin.getServer().getPluginManager().callEvent(
                                new ClusterOutboxEvent(delivery.event(), delivery.consumerId()));
                        plugin.db().txCritical(tx -> OutboxStore.acknowledgeForConsumer(tx,
                                delivery.event().eventId(), delivery.consumerId(), instanceId, Sql.now(tx)))
                                .whenComplete((acknowledged, failure) -> {
                                    polling.set(false);
                                    if (failure != null) {
                                        immediateDrainCount.set(0);
                                        plugin.getLogger().log(Level.WARNING, "Cluster outbox acknowledgement failed",
                                                Db.unwrap(failure));
                                    } else {
                                        if (!Boolean.TRUE.equals(acknowledged)) {
                                            plugin.getLogger().warning("Cluster outbox lease was lost before acknowledgement: "
                                                    + delivery.event().eventId());
                                        }
                                        continueDrain();
                                    }
                                });
                    } catch (RuntimeException failure) {
                        retry(delivery, failure);
                    }
                });
            } catch (RuntimeException schedulingFailure) {
                retry(delivery, schedulingFailure);
            }
        });
    }

    private CompletableFuture<Void> prepareEvent(OutboxStore.Event event) {
        CompletableFuture<Void> prepared = CompletableFuture.completedFuture(null);
        if ("CURRENCY_RELOAD".equals(event.eventType())) {
            CompletableFuture<Void> reload = plugin.currencies().reload();
            if (reload == null) throw new IllegalStateException("Currency reload returned no completion signal.");
            prepared = reload;
        }
        for (Module module : plugin.modules().values()) {
            prepared = prepared.thenCompose(ignored -> {
                CompletableFuture<Void> next = module.onClusterEvent(event);
                return next == null ? CompletableFuture.completedFuture(null) : next;
            });
        }
        return prepared;
    }

    private void retry(OutboxStore.Delivery delivery, Throwable failure) {
        long delay = Math.min(60_000L, 1_000L << Math.min(6, delivery.event().attempts()));
        plugin.db().txCritical(tx -> {
            long now = Sql.now(tx);
            return OutboxStore.retryForConsumer(tx, delivery.event().eventId(), delivery.consumerId(), instanceId,
                    now, Math.addExact(now, delay), failure.toString(), 8);
        }).whenComplete((retried, retryFailure) -> {
            polling.set(false);
            if (retryFailure != null) {
                immediateDrainCount.set(0);
                plugin.getLogger().log(Level.SEVERE, "Cluster outbox retry persistence failed",
                        Db.unwrap(retryFailure));
            } else {
                // The failed delivery is delayed or dead-lettered; continue with a bounded burst.
                continueDrain();
            }
            plugin.getLogger().log(Level.WARNING, "Cluster outbox listener failed for "
                    + delivery.event().eventId(), failure);
        });
    }

    void stop() {
        if (!stopped.compareAndSet(false, true)) return;
        heartbeatGeneration.incrementAndGet();
        heartbeatHealthy.set(false);
        markNotReady();
        readiness.completeExceptionally(new java.util.concurrent.CancellationException("Cluster coordinator stopped."));
        if (heartbeatTask != null) heartbeatTask.cancel();
        if (redisBus != null) redisBus.close();
        if (pollTask != null) pollTask.cancel();
        if (cleanupTask != null) cleanupTask.cancel();
        // The process UUID predicate makes this safe even during partial startup:
        // only this process, or an unclaimed placeholder, can be marked offline.
        try {
            plugin.db().txClusterControl(tx -> {
                boolean markedOffline = ClusterNodeStore.markOffline(tx, serverId, instanceId, Sql.now(tx));
                if (markedOffline) {
                    Sql.exec(tx, "DELETE FROM cluster_player_presence WHERE server_id=?", serverId);
                }
                return null;
            }).get(5, TimeUnit.SECONDS);
        } catch (Exception failure) {
            plugin.getLogger().log(Level.WARNING, "Could not mark cluster node offline cleanly", failure);
        }
    }
}
