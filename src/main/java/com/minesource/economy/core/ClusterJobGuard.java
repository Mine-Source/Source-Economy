package com.minesource.economy.core;

import java.sql.SQLException;
import java.util.UUID;

/**
 * Transaction-scoped guard for scheduled jobs that must run on only one cluster node.
 * The lease and fencing watermark are acquired, validated, and released in the same
 * SQL transaction as the job's effects.
 */
public final class ClusterJobGuard implements AutoCloseable {
    private final Tx tx;
    private final DistributedLockStore.Lease lease;

    private ClusterJobGuard(Tx tx, DistributedLockStore.Lease lease) {
        this.tx = tx;
        this.lease = lease;
    }

    /**
     * Returns a no-op guard when clustering is disabled, an acquired guard when this
     * node owns the job, or null when another node currently owns it.
     */
    public static ClusterJobGuard acquire(Tx tx, SourceEconomyPlugin plugin, String jobName)
            throws SQLException {
        if (tx == null || plugin == null || jobName == null
                || !jobName.matches("[A-Za-z0-9_.:-]{1,128}")) {
            throw new IllegalArgumentException("Invalid cluster job guard request");
        }
        if (!plugin.clusterEnabled()) {
            return new ClusterJobGuard(tx, null);
        }

        long now = Sql.now(tx);
        String serverId = plugin.clusterServerId();
        String instanceId = plugin.clusterInstanceId();
        if (instanceId == null || !ClusterNodeStore.isCurrentInstance(
                tx, serverId, instanceId, now, plugin.clusterOnlineWindowMillis())) return null;
        if (serverId.length() > 80) serverId = serverId.substring(0, 80);
        String ownerId = serverId + ":" + UUID.randomUUID();
        DistributedLockStore.Lease acquired = DistributedLockStore.acquire(
                tx, jobName, ownerId, now, 300_000L);
        if (acquired == null) return null;
        long verifiedAt = Sql.now(tx);
        if (!ClusterNodeStore.isCurrentInstance(
                tx, plugin.clusterServerId(), instanceId, verifiedAt, plugin.clusterOnlineWindowMillis())) {
            DistributedLockStore.release(tx, acquired, verifiedAt);
            return null;
        }
        if (!DistributedLockStore.fence(tx, jobName, acquired, verifiedAt)) {
            DistributedLockStore.release(tx, acquired, verifiedAt);
            return null;
        }
        return new ClusterJobGuard(tx, acquired);
    }

    @Override
    public void close() throws SQLException {
        if (lease != null) DistributedLockStore.release(tx, lease, Sql.now(tx));
    }
}
